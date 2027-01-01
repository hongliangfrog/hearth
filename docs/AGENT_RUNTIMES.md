# 智能体运行位置：家里（Hermes / DeepSeek Harness）与手机（云端模型）

> 版本：v1 ｜ 日期：2026-09-29 ｜ 相关：[ENGINE_INTEGRATION.md](ENGINE_INTEGRATION.md)、[ADR 0001](adr/0001-framework-agnostic-engine.md)

## 1. 目标

- **不重复造轮子**：智能体的循环、工具调用、上下文压缩、子智能体、重试，交给成熟框架（Hermes、DeepSeek Harness）。Hearth 只负责家庭的数据、工具、授权、隐私和主动性。
- **手机上也能跑智能体**：家里主机关机或连不上时，手机直接调用云端大模型，也能使用家庭工具。
- **能力随框架和模型一起升级**：换框架、换模型只改配置，家庭数据、工具和规则都不用动。

## 2. 三种运行位置

| 运行位置                    | 智能体框架                          | 模型                                   | 家庭工具                                            | 适合                                   |
| --------------------------- | ----------------------------------- | -------------------------------------- | --------------------------------------------------- | -------------------------------------- |
| **家里 · Hermes**（默认）   | Hermes Agent                        | 经 Hearth 模型网关（本地优先）         | Hearth MCP                                          | 日常对话，数据不出家门                 |
| **家里 · DeepSeek Harness** | `dsh --profile sdk`，JSON-RPC stdio | DeepSeek 官方 API，或指向 Hearth 网关  | Hearth MCP（`dsh-mcp-client`，Streamable HTTP）     | 复杂任务：多步规划、子智能体、长上下文 |
| **手机 · 云端直连**（新增） | App 内置的轻量循环（OpenAI 兼容）   | 用户配置的云端模型（DeepSeek、通义等） | Hearth `/api/v1/agent/tools`（与 MCP 同一执行管线） | 在外面、家里主机离线、需要更快的回复   |

三种方式共用一个“家庭工具执行管线”：参数校验 → 授权决策 → 执行 / 待确认 / 拒绝 → 审计 → 管家日志。**所有写操作都在家里的 Hearth 上执行、受同一套授权规则约束**，与智能体跑在哪里无关。

## 3. DeepSeek Harness 接入

对接 DeepSeek Harness 官方的 SDK 协议（`dsh-sdk-protocol`：以换行分隔的 JSON-RPC 2.0，走 stdio）：

| 方法             | 方向         | Hearth 的用法                                                       |
| ---------------- | ------------ | ------------------------------------------------------------------- |
| `initialize`     | Hearth → dsh | 启动时握手一次：工作目录、provider、model、可选 reasoningEffort     |
| `session/prompt` | Hearth → dsh | 每轮对话发一次；sessionId 使用 Hearth 会话 ID                       |
| `session.event`  | dsh → Hearth | 取 `assistant/message` 文本、`tool/call`、`tool/result`、`turn/end` |
| `session.status` | dsh → Hearth | `idle` 表示本轮结束                                                 |
| `shutdown`       | Hearth → dsh | 退出时关闭子进程                                                    |

- **进程**：Hearth 以子进程方式启动 `dsh --profile <profile>`，按需启动、常驻复用，崩溃后下次对话自动重启；环境变量只传白名单（`DSH_HOME`、所需 API Key 等）。
- **会话**：dsh 自己维护会话历史，Hearth 只发送本轮输入；第一次进入某个会话时，把 Hearth 保存的历史和情境快照作为前文一起发送。
- **家庭工具**：在 dsh profile 的 `cordis.patch.yml` 加一条 `dsh-mcp-client`（`transport: streamable-http`，指向 `http://127.0.0.1:8700/mcp`，带引擎令牌），工具会以 `mcp__hearth__matter_create` 的名字出现。
- **取消**：dsh 协议没有取消单轮的方法，只能关闭进程。取消时 Hearth 停止转发本轮事件；如果连续取消，重启子进程。
- **模型**：
  - 数据不出家门：在 dsh 里用 `dsh-llm-pi-ai` 声明一个 OpenAI 兼容的 provider，指向 Hearth 模型网关（`/llm/v1`），由 Hearth 的隐私路由决定走家里还是云端；
  - 直接用 DeepSeek 官方：`provider: deepseek-official`，此时发给 dsh 的内容会到达 DeepSeek，需要主人明确同意（见第 5 章）。

版本锁定：dsh 目前处于 developer preview，协议没有版本协商。适配器只依赖上面五个方法和四种事件；`hearthd doctor` 会检查握手返回的 `serverInfo.name` 是否为 `deepseek-harness-sdk-runtime`。

配置示例见 `config/hearth.example.yaml` 与 `deploy/dsh/`。

## 4. 手机端智能体（云端直连）

### 4.1 工作方式

```text
手机 App
  ├─ 智能体循环（Kotlin，OpenAI 兼容 chat/completions + tools，流式）
  │     └─ 模型：用户在设置里配置的云端 API（地址、模型名、Key 存在手机安全芯片加密区）
  └─ 工具调用 → Hearth  GET  /api/v1/agent/tools          工具清单（名称、说明、JSON Schema）
                      POST /api/v1/agent/tools/{name}     执行（与 MCP 同一管线，身份来自设备令牌）
```

- 工具清单由 Hearth 下发，App 不内置任何工具定义：Hearth 新增工具，手机自动可用。
- 循环有上限：最多 6 轮工具调用、单轮 2 分钟；超出后如实告诉用户。
- 对话仍保存在 Hearth（`POST /api/v1/conversations/{id}/turns` 记录用户输入与最终回复），换设备、换引擎都能看到。
- 家里连不上时：只能纯对话，不调用家庭工具（没有数据可用），界面明确提示“现在连不上家里，管家看不到家里的数据”。

### 4.2 隐私边界

手机直连云端意味着对话内容和工具返回的家庭数据会发给云端模型。因此：

- 默认关闭。开启时需要主人勾选同意，并选择允许交给云端的数据范围：
  - **仅对话**：不发送任何工具（云端模型只能聊天）；
  - **对话 + 只读工具**：可以查简报、查账、看事务、看目标；
  - **对话 + 全部工具**：还可以建事务、改提醒、记目标进展（写操作仍按授权规则，需要确认的照样需要确认）。
- Hearth 端强制执行：`/api/v1/agent/tools` 只下发范围内的工具，执行时再校验一次；每次调用写审计，出网记录页可见。
- 工具返回里去掉私有标记之外，不做额外脱敏；**只有主人明确同意的范围才会发出去**。

### 4.3 端侧模型（预留）

`OnDeviceLlm` 接口已预留。手机端侧模型成熟后，同一个智能体循环可以把模型换成端侧，数据完全不出手机，其余不变。

## 5. 选择建议

| 场景                   | 建议                                                                                          |
| ---------------------- | --------------------------------------------------------------------------------------------- |
| 家里有强显卡           | 家里 · Hermes 或 DeepSeek Harness，模型指向 Hearth 网关                                       |
| 家里只有弱显卡（当前） | 复杂任务用 DeepSeek Harness + DeepSeek 官方模型（需同意出网）；日常用手机云端直连（只读工具） |
| 在外面、家里主机休眠   | 手机云端直连；家里在线时工具可用                                                              |
| 完全不想出网           | 只用家里 · Hermes，本地模型                                                                   |

## 6. 验收

1. `hearthd doctor`：dsh 握手成功，能看到 `mcp__hearth__*` 工具。
2. 在手机上把默认引擎切到 DeepSeek Harness，说“周五前交研学费 380”：dsh 调用 `mcp__hearth__matter_create`，今天页出现这件事。
3. 手机开启云端直连（只读工具），问“这周钱花哪了”：手机调用 `finance_query`，出网记录里有这次工具调用。
4. 云端直连在“只读”范围下尝试建事务：Hearth 返回 403，模型如实告诉用户。
5. 关掉家里的 Hearth：手机云端直连仍能对话，并提示连不上家里。
