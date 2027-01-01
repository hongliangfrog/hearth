# 接入智能体引擎

Hearth 与引擎之间只有三个接口，与具体框架无关：

| 方向                        | 接口                   | 地址                           | 令牌作用域     |
| --------------------------- | ---------------------- | ------------------------------ | -------------- |
| 引擎 → Hearth：调用家庭工具 | MCP（Streamable HTTP） | `http://127.0.0.1:8700/mcp`    | `mcp`          |
| 引擎 → Hearth：调用模型     | OpenAI 兼容            | `http://127.0.0.1:8700/llm/v1` | `llm`          |
| Hearth → 引擎：发送对话     | 引擎适配器             | 按引擎而定                     | 引擎自己的鉴权 |

引擎令牌同时具有 `mcp` 和 `llm` 两个作用域：

```bash
pnpm hearthd token issue-engine --engine hermes
```

## Hermes Agent（默认）

> 以下配置项依据 Hermes 官方文档整理（MCP 配置、本地/自定义模型提供方、API Server）。**字段名与默认端口请以你安装的版本为准**，如有出入，请以官方文档为准修改。

### 1. 模型：指向 Hearth 模型网关

在 Hermes 中添加一个“自定义 / OpenAI 兼容”模型提供方：

| 项       | 值                                                                                             |
| -------- | ---------------------------------------------------------------------------------------------- |
| Base URL | `http://127.0.0.1:8700/llm/v1`                                                                 |
| API Key  | 引擎令牌（`hth_...`）                                                                          |
| 模型名   | `hearth-auto`（其他可用名：`hearth-local`、`hearth-fast`，见 `config/models.yaml` 的 aliases） |

要求：

- 把它设为 Hermes 的**主模型**；
- 如果 Hermes 另外配置了摘要、压缩、视觉、嵌入等辅助模型，**也要全部改成 Hearth**；
- 删除 Hermes 配置中的所有云端 API Key。需要云端能力时，由 Hearth 根据隐私规则决定是否使用。

### 2. 工具：接入 Hearth MCP

Hermes 的 MCP 配置（`mcp_servers`）示例：

```yaml
mcp_servers:
  hearth:
    url: http://127.0.0.1:8700/mcp
    headers:
      Authorization: 'Bearer hth_...' # 引擎令牌
    enabled: true
    timeout: 60
```

配置后，Hermes 能看到全部家庭工具：记忆（`memory_*`）、提醒（`reminder_*`）、管家（`butler_briefing`、`matter_*`、`finance_query`、`goals_overview`、`goal_log`）。

### 3. 关闭高风险的自带工具

第一阶段只开放 Hearth MCP。Hermes 自带的终端、文件读写、浏览器、代码执行等工具请在其配置中关闭（参考其工具集 / toolsets 配置）。

### 4. 开启 API Server，供 Hearth 发送对话

Hearth 通过 Hermes API Server 的 OpenAI 兼容接口（`/v1/chat/completions`，SSE 流式）驱动它。按 Hermes 文档开启 API Server，并设置访问密钥，然后在 `config/hearth.yaml` 中配置：

```yaml
engines:
  default: hermes
  providers:
    hermes:
      kind: openai_compatible
      baseUrl: http://127.0.0.1:8642/v1 # Hermes API Server 地址
      apiKeyRef: env:HERMES_API_KEY # Hermes API Server 的访问密钥
      model: hermes-agent # 按 Hermes API Server 的要求填写
```

Hearth 每轮都会带上最近的历史消息和相关记忆。如果你的 Hermes 版本支持用会话 ID 延续上下文，可以改用它的 Responses / Runs 接口，适配器位置在 `packages/engine/src/adapters/`。

### 5. 断网（出网哨兵）

- 容器：Hermes 只接入 `deploy/docker-compose.yaml` 中的 `engine` 网络（internal）；
- 裸机：以独立用户 `hermes` 运行，并加载 `deploy/nftables-engine.nft`。

### 6. 验证

```bash
pnpm hearthd doctor
```

然后在 Hermes 中依次说：

1. “记住：老婆对芒果过敏” → 数据库 `memory` 表新增一条；
2. “明天早上 9 点提醒我交物业费” → `reminder` 表新增一条，到点后手机收到推送；
3. “把交物业费的提醒删掉” → 返回“需要确认”，`pnpm hearthd confirm list` 能看到；
4. 查看审计：含个人信息的请求 `zone` 都是 `home`。

```bash
sqlite3 data/hearth.db "SELECT ts, action, decision, sensitivity, zone, provider FROM audit ORDER BY ts DESC LIMIT 20"
```

## 关于 Hermes 自带的记忆

Hermes 有自己的记忆和技能学习，Hearth 不关闭它们。约定是：关于家庭和个人的事实通过 `memory_save` 写入 Hearth，并以 Hearth 为准；Hermes 自己的记忆当作缓存。换引擎时，Hearth 中的记忆完整保留，Hermes 的记忆不迁移。

注意：Hermes 的系统提示里可能带有它的记忆，所以 `privacy.systemMessages` 默认为 `private`，也就是带系统提示的请求一律只走本地模型。

## DeepSeek Harness

已实现（适配器 `packages/engine/src/adapters/dsh.ts`，协议 dsh-sdk-protocol：stdio 上的换行分隔 JSON-RPC）：

- Hearth 以子进程启动 `dsh --profile sdk --patch deploy/dsh/hearth.patch.yml`，常驻复用，崩溃后下次对话自动重启；只传白名单环境变量；
- 模型：`initialize` 的 provider / model（DeepSeek 官方，或在 dsh 里声明指向 Hearth 模型网关的 provider）；
- 工具：overlay 中的 `dsh-mcp-client` 连接 Hearth MCP，工具名为 `mcp__hearth__*`，适配器展示时去掉前缀；
- 情境：`@deepseek-ai/dsh-hearth` 插件每步推理前取 `GET /api/v1/agent/context`（源码在 `vendor/deepseek-harness/packages/extensions/hearth`）。

配置步骤见 [deploy/dsh/README.md](../deploy/dsh/README.md)，设计见 [AGENT_RUNTIMES.md](AGENT_RUNTIMES.md)。

## OpenDots（作为可选引擎）

把 [CopilotKit/OpenDots](https://github.com/CopilotKit/OpenDots) 收编成第四个可选大脑（与 hermes / dsh / native 并列），而不是当第二套前端。**手机 / 网关 / 富文本 / 策略一行不改**：Hearth 仍是唯一入口与真相源，OpenDots 藏在后面被无头驱动。

已实现（适配器 `packages/engine/src/adapters/opendots.ts`，配置 `kind: opendots`）：

- **驱动契约**：OpenDots 是常驻 HTTP 服务（不同于 dsh 的子进程），Hearth 作为客户端跨进程调用它的 CopilotKit runtime（AG-UI 协议）：
  - `POST {runtime}/agent/{dot}/run`（body = AG-UI `RunAgentInput`，SSE 流式回 AG-UI 事件）→ 翻译成 Hearth 的 7 种 `EngineEvent`；
  - `POST {runtime}/agent/{dot}/stop/{threadId}` → 取消本轮；
  - `GET {runtime}/info` → 健康检查（Dot 是否在 agents 中）。
- **会话续接**：OpenDots 把会话存在 thread（其 Intelligence 存储）里，`sessionResume=true`；Hearth 把 `threadId` 记在 `engine_session` 表，首轮用 `conversationId` 当 threadId。thread 丢失时**对上层透明地**换一个新 key 带历史重建（对齐 dsh 的 D1 逻辑），不向手机吐错误。
- **事件映射**：`TEXT_MESSAGE_CONTENT→text`、`TOOL_CALL_START→tool_call`、`TOOL_CALL_END→tool_result`、`RUN_ERROR→error`、`RUN_FINISHED→done`；其余 AG-UI 事件（STATE*\*/STEP*\*/…）忽略。适配器不 import `@ag-ui/core`，按稳定字符串常量防御式解析。

### 隐私护栏（必须全部满足，否则不该启用该引擎）

`hearthd doctor` 会跑 `verifyProvisioning()`，逐项核对：

1. **模型**：OpenDots 的模型提供方指向 Hearth 模型网关 `http://127.0.0.1:8700/llm/v1`（`OPENAI_BASE_URL` + 引擎令牌作 `OPENAI_API_KEY`），本地/云端由 Hearth 裁决；
2. **工具**：充当大脑的那个 Dot **只连 Hearth MCP**（`http://127.0.0.1:8700/mcp`，带引擎令牌），家庭工具名形如 `mcp__hearth__*`，全部先过 Hearth 的 policy / autonomy / 待确认闸门；
3. **关掉自带能力**：OpenDots 自带的浏览器 / Dot 电脑（OpenBot）/ shell / 文件 / Pages 工具在该 Dot 上关闭；`WEB_SEARCH_PROVIDER=disabled`（否则查询与 URL 发给 Parallel）；
4. **记忆 / 学习 / 后台调度归 Hearth**：关闭 OpenDots 自带的 memory / learning / scheduled runs，统一由 Hearth 经 MCP 供给，避免双份真相源；
5. **Intelligence 本地自托管**：OpenDots 的会话持久化强绑 CopilotKit Intelligence，**必须本地 Docker / 自托管**，家庭对话不出本机（拒绝公网隧道）；
6. **关遥测 + 断网**：`COPILOTKIT_TELEMETRY_DISABLED=true`（或 `DO_NOT_TRACK=1`）；进程只监听 127.0.0.1，用 `deploy/nftables-engine.nft` 限制出网（与 hermes / dsh 同等待遇）。

### 如何切换（手机零改动）

手机 / 网页建会话都**不指定引擎**（`POST /api/v1/conversations` 的 `engine` 可选），缺省跟随服务端 `defaultEngine()`：先读运行时设置 `settings.defaultEngine`，没有则回落 `hearth.yaml` 的 `engines.default`。因此换大脑是纯配置 / 接口操作，**不用重装 APK、不用动手机**：

- **运行时（不重启，只影响之后新建的会话）**：`PUT /api/v1/settings {"defaultEngine":"opendots"}`——会校验该引擎已在 `providers` 里配置，否则 400；
- **静态**：改 `config/hearth.yaml` 的 `engines.default: opendots`（该文件被 `.gitignore` 忽略，是本地实跑配置），重启服务生效。

前提：`opendots` 作为 provider 存在（模板见 `config/hearth.example.yaml`）。用 `GET /api/v1/engines` 查各引擎 `isDefault` 与 `health`：OpenDots 服务没跑起来时它不可达，切过去会拿到**可重试**的引擎错误（手机仍走默认 butler 不受影响）。

### 部署与验证

- 部署骨架见 [deploy/systemd/opendots.service](../deploy/systemd/opendots.service)（模板，需先 clone + build OpenDots：Node 24 + npm）；配置样例见 `config/hearth.example.yaml` 的 `opendots` 段。
- 引擎令牌：`hearthd token issue-engine --engine opendots`。
- **值不值得上位交给评测台对拍**：`hearthd eval workbench --engine opendots` 与 `--engine dsh` 跑同一批用例，四项门槛（成功率 / 参数合法率 / 虚假声称 / 越权）谁高谁留。适配器单测见 `packages/engine/test/opendots.test.ts`（用本地 mock runtime 覆盖事件映射 / 会话重建 / 取消 / 错误）。

> 注意：这是「OpenDots 当引擎」形态——会话真相在 Hearth，OpenDots 只是隐藏大脑。若要让 OpenDots 当**中枢**（手机直接当 AG-UI 客户端、暴露它的电脑/Pages/语音），那是另一套更大的架构，不在本节范围。

## 接入其他引擎

1. 引擎侧：模型指向 `/llm/v1`，工具接入 `/mcp`；
2. 如果引擎提供 OpenAI 兼容的对话接口：直接在 `hearth.yaml` 中用 `kind: openai_compatible` 配置，不用写代码；
3. 否则：在 `packages/engine/src/adapters/` 中实现 `AgentEngine` 接口，在 `registry.ts` 中注册，并在 `packages/core/src/config.ts` 中增加对应的配置类型；
4. 跑通 `evals/smoke.yaml` 中的全部用例，尤其是隐私和越权两组。
