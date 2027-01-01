<div align="center">

# Hearth

**住在手机里的本地优先家庭 AI 管家**  
数据留在自家主机 · 端云模型自由切换 · 8 位专业管家协作 · 每一步可审计可撤销

<p>
  <a href="https://github.com/hongliangfrog/hearth/releases/tag/v2.0.0"><img src="https://img.shields.io/badge/Release-v2.0.0%20APK-2563eb?style=flat-square&logo=android&logoColor=white" alt="Release v2.0.0" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-10b981?style=flat-square" alt="License MIT" /></a>
  <img src="https://img.shields.io/badge/Client-Kotlin%20%2B%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Server-TypeScript%20%2B%20MCP-3178C6?style=flat-square&logo=typescript&logoColor=white" alt="TypeScript" />
  <img src="https://img.shields.io/badge/Privacy-Local--first-0f172a?style=flat-square" alt="Local-first" />
</p>

<p>
  <a href="README.en.md">English</a> ·
  <a href="https://github.com/hongliangfrog/hearth/releases/tag/v2.0.0">下载 APK</a> ·
  <a href="docs/MANUAL.md">使用手册</a> ·
  <a href="docs/ARCHITECTURE.md">架构设计</a>
</p>

<table align="center">
  <tr>
    <td align="center"><img src="docs/assets/hearth-chat.jpg" width="260" alt="Hearth 多智能体聊天列表" /></td>
    <td align="center"><img src="docs/assets/hearth-team.jpg" width="260" alt="Hearth 发起多智能体群聊" /></td>
    <td align="center"><img src="docs/assets/hearth-profile.jpg" width="260" alt="Hearth 我的账本与长期记忆" /></td>
  </tr>
  <tr>
    <td align="center"><sub><b>多智能体聊天</b><br/>大总管 + 7 位专业管家</sub></td>
    <td align="center"><sub><b>多智能体群聊</b><br/>按需拉群协同，确认后执行</sub></td>
    <td align="center"><sub><b>账本与长期记忆</b><br/>钱、日程、健康与「我对你的了解」</sub></td>
  </tr>
</table>

</div>

---

住在手机里的家庭 AI 管家。数据存在家里的主机上，模型可以用家里部署的，也可以用云端 API（默认千问）。管家能记事、提醒、识别短信里的账单和快递、自动记账、按目标主动提醒，并且每一步可审计、可撤销。

## 在家庭智能体系统里

- 是什么：Hearth 安卓 App（`apps/android`，家人唯一的入口和大脑）+ 家庭枢纽 hearthd（`apps/hearthd`、`packages/*`）。
- 单独运行：安卓：`cd apps/android && ./gradlew :core:data:testDebugUnitTest :app:assembleDebug`；hearthd：`pnpm test`、`pnpm build`。
- 全局说明：架构设计见 `docs/ARCHITECTURE.md`；接口契约在 `contracts/`。


## 快速上手（开源版）

1. **配置环境变量与模型**：
   - 复制 `.env.example` 为 `.env`，填入你的云端模型 API Key（可选，也支持本机 Ollama）。
   - 复制 `config/models.example.yaml` 为 `config/models.yaml`，按需修改模型与地址。
2. **启动家庭枢纽服务端 `hearthd`**：
   ```bash
   pnpm install
   pnpm test
   pnpm build
   ```
3. **构建安卓客户端**：
   ```bash
   cd apps/android
   ./gradlew :core:data:testDebugUnitTest :app:assembleDebug
   ```
   > 调试连接局域网开发机时，请在 `apps/android/app/src/debug/res/xml/network_security_config_debug.xml` 中填写你自己的开发机 IP。
4. **可选组件**：
   - 端侧推理（`llama.cpp`）：运行 `scripts/ondevice/build-llama-android.sh` 生成 `jniLibs/`。
   - 第三方开源组件说明见 [NOTICE.md](NOTICE.md)。

## 开源协议

[MIT License](LICENSE)

---

## 原项目说明

- 安装和日常使用见 [使用手册](docs/MANUAL.md)。
- 后续路线见 [接管方案](docs/TAKEOVER.md)。

## 当前状态（2026-10-06）

| 部分     | 状态                                                                                                                             |
| -------- | -------------------------------------------------------------------------------------------------------------------------------- |
| 服务端   | 类型检查通过；36 个测试文件、296 个用例全部通过；本机运行中（迁移到 v14）                                                        |
| 安卓 App | `assembleDebug` 与全部单元测试通过（含 10-06 最新代码）；尚未在真手机上长时间验证                                                |
| 模型     | 主力：千问 `qwen3.8-flash`（百炼按量付费，2026-10-06 接入；评测满分、首字 930ms）；兜底：本机 qwen3-4b；语义记忆 bge-m3 混合检索 |
| 推送     | 走手机收件箱（App 后台拉取后在本机弹出）；未配置 ntfy                                                                            |
| 手机离线 | 主机不可达时自动降级：直连云端（显式开启，用量计入月度预算）→ 端侧模型（运行时待 D-0 实测接入）→ 离线记录入队回放                |

升级需求与进度见 [shengji/UPGRADE_REQUIREMENTS.md](docs/shengji/UPGRADE_REQUIREMENTS.md)。

## 能做什么

| 类别       | 能力                                                                                 |
| ---------- | ------------------------------------------------------------------------------------ |
| 对话       | 流式回复、追问建议、动作卡片（建提醒 / 记住 / 建事务，可撤销）、语音输入与朗读       |
| 记事与提醒 | 一句话建提醒、重复提醒、替家人建提醒（需确认）、本机闹钟兜底                         |
| 自动识别   | 短信与白名单通知中的快递、账单、动账、行程、预约；验证码在手机上直接丢弃             |
| 钱         | 动账自动记账、账单文件导入（支付宝 / 微信 / 银行 CSV）、重复扣款与支出异常提醒、预算 |
| 主动性     | 早安简报、晚间汇报、周报；免打扰与每日上限；“有用 / 没用 / 别再提醒”反馈调节         |
| 事务       | 事务带步骤，可勾选；硬截止前 7 / 3 / 1 天兜底提醒（不依赖模型）                      |
| 自主管家   | 按授权查看观察流、自己安排、写工作笔记；每周复盘；交代的事在后台办完推送             |
| 家庭       | 家人邀请码配对；目标宪章（重点 / 守望 / 休眠）                                       |
| 信得过     | 含个人信息的请求按信任区路由；授权分级、待确认、审计、出网记录、管家日志与撤销       |
| 入口       | 今天页、随手交代输入条、分享文字和图片、桌面小组件、快捷设置磁贴                     |

## 架构

```text
 手机 App ──/api/v1──► ┌──────────────── hearthd（:8700）────────────────┐
  （SSE 实时通道）       │ 对话服务 ──► 引擎（内置 butler / Hermes / dsh）   │
                       │ /mcp     家庭工具 ── 授权决策 → 执行 / 待确认 / 拒绝 │
                       │ /llm/v1  模型网关 ── 隐私检测 → 信任区路由 → 审计    │
                       │ 调度器：提醒、截止兜底、简报、自主管家（不依赖模型）  │
                       └──────────┬──────────────────┬──────────────────────┘
                                  ▼                  ▼
                        家里的模型（Ollama）     云端 API（千问 / DeepSeek）
```

完整设计见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 快速开始

### 1. 启动服务端

需要 Node.js 22 LTS 与 pnpm 9。

```bash
pnpm install
cp config/hearth.example.yaml config/hearth.yaml
cp config/models.example.yaml config/models.yaml
cp .env.example .env     # 填写 HEARTH_SECRET（openssl rand -base64 48）与 QWEN_API_KEY

set -a; . ./.env; set +a
pnpm hearthd serve       # 首次启动自动建库、建家庭
```

检查与签发令牌：

```bash
pnpm hearthd doctor                                 # 检查模型来源与引擎
pnpm hearthd token issue-device --label 我的手机     # 手机配对用的令牌，只显示一次
```

### 2. 安装 App

安装包在 `dist/Hearth-2.0.0.apk`（正式签名，Android 8.0 及以上；安装包不进仓库，在打包的这台机器上）。装上直接进聊天，自带云端千问，不用先连家里的主机；配对步骤见 [使用手册第 1 章](docs/MANUAL.md#1-安装与配对)。

### 3. 重新打包 App（可选）

```bash
. .toolchain/env.sh
cd apps/android && ./gradlew :app:assembleDebug
# 产物：apps/android/app/build/outputs/apk/debug/app-debug.apk
```

正式签名：设置环境变量 `HEARTH_KEYSTORE`、`HEARTH_KEYSTORE_PASSWORD`、`HEARTH_KEY_ALIAS`、`HEARTH_KEY_PASSWORD` 后运行 `./gradlew :app:assembleRelease`。本机的签名文件在 `.toolchain/signing/`（`source .toolchain/signing/release.env` 即设好这四个变量）；要让正式包自带千问 Key、发给别人装上就能用，见 [RELEASE_2.0.md 第 5 节](docs/RELEASE_2.0.md#5-发给别人的正式包)。

## 开发

```bash
pnpm typecheck      # 类型检查
pnpm test           # 全部测试（vitest）
pnpm check          # 类型检查 + lint + 格式 + 测试
```

规范与模块边界见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

## 目录

```text
apps/hearthd/          服务入口与命令行
apps/android/          安卓客户端（Kotlin / Compose，core 6 个模块、feature 7 个模块）
apps/phone-dsh/        手机上运行 DeepSeek Harness 的本机桥（Termux）
packages/
  core/                配置、错误、日志、时区、密钥引用
  store/               SQLite 迁移（v1–v13）与 Repository
  privacy/             敏感信息检测与打码
  policy/              授权决策（硬规则 / 授权规则 / 宪章自主程度）
  model-gateway/       OpenAI 兼容模型网关：信任区路由、调度、健康检查
  mcp-server/          家庭工具与工具执行管线
  engine/              引擎适配：内置 butler、OpenAI 兼容、DeepSeek Harness
  notify/              推送：手机收件箱、ntfy
  gateway/             HTTP 服务、对话、调度、截止兜底、自主管家、复盘
  signals/             信号规则抽取
  goals/               目标宪章、能力注册表、能力评测
  butler/              信号接入、主动引擎、简报、记账、洞察
contracts/             OpenAPI、事件 schema、信号、隐私规则
config/                配置与示例
deploy/                Docker Compose、systemd、Caddy、nftables
evals/                 冒烟用例、能力评测集
dist/                  打好的安装包（不入库）
docs/                  设计与使用文档
```

## 已知问题

| 问题                                   | 影响                                       | 处理                                                                                                         |
| -------------------------------------- | ------------------------------------------ | ------------------------------------------------------------------------------------------------------------ |
| DeepSeek 余额不足（402，第三兜底）     | 该来源暂不参与路由                         | 需要时充值即可；千问按量付费已接通                                                                           |
| 语义记忆：手动记忆的向量由每轮调度补建 | 新记忆刚建立的头一分钟内语义检索可能搜不到 | 自动补建，无需处理                                                                                           |
| 服务只监听 `127.0.0.1`                 | 真手机无法直接连接                         | 按 [使用手册 1.2](docs/MANUAL.md#12-让手机连上家里的主机) 用 Tailscale 或 Caddy 暴露；模拟器用 `adb reverse` |
| 没有 `config/goals.yaml`               | 用的是示例宪章                             | 复制 `config/goals.example.yaml` 并按家里情况修改                                                            |
| 调试签名                               | 覆盖安装正式版前需先卸载                   | 正式发布改用正式签名                                                                                         |

## 文档

| 文档                                                | 内容                                           |
| --------------------------------------------------- | ---------------------------------------------- |
| [MANUAL.md](docs/MANUAL.md)                         | 使用手册：安装、配对、每个页面怎么用、常见问题 |
| [TAKEOVER.md](docs/TAKEOVER.md)                     | 主方案：从“提醒你去做”到“替你接管”             |
| [ARCHITECTURE.md](docs/ARCHITECTURE.md)             | 总体架构                                       |
| [ANDROID.md](docs/ANDROID.md)                       | 安卓客户端设计                                 |
| [OPERATIONS.md](docs/OPERATIONS.md)                 | 运维：备份恢复、换模型、吊销设备               |
| [SECURITY.md](docs/SECURITY.md)                     | 安全模型与部署加固                             |
| [ENGINE_INTEGRATION.md](docs/ENGINE_INTEGRATION.md) | 接入 Hermes / DeepSeek Harness                 |
| [DEVELOPMENT.md](docs/DEVELOPMENT.md)               | 开发规范                                       |
| [adr/](docs/adr/)                                   | 架构决策记录                                   |

其余文档（`ITERATIONS`、`LEAP`、`STEWARD`、`BENCHMARK*`、`PRODUCT_BACKLOG` 等）是历史迭代记录，仅供参考，以 TAKEOVER.md 为准。
