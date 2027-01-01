# Hearth 当前系统架构图（文字版）

> 日期：2026-10-07 ｜ 对照代码版本：当前工作区（三模式升级前夜）
> 配套阅读：[ARCHITECTURE.md](ARCHITECTURE.md)（产品架构 v4.5）、[shengji/THREE_MODE_UPGRADE.md](shengji/THREE_MODE_UPGRADE.md)（三模式升级方案）
> 本篇只回答一个问题：**现在这一刻，系统实际长什么样、请求实际怎么走。**

## 1. 全局总览

四个部署位置：手机 App、家里主机（hearthd）、手机 Termux（可选的 DeepSeek Harness）、外部云 API。

```
                         ┌───────────────────────────────────────────────┐
                         │              外部云模型 API                    │
                         │  阿里云百炼 dashscope（qwen3.8-flash 按量付费） │
                         │  DeepSeek 官方 API（harness 用）               │
                         └──────────▲──────────────────────▲─────────────┘
                                    │ ②HTTPS 直连 SSE      │ ④HTTPS（dsh 内部）
                                    │ （云端直连模式,       │
                                    │   出厂内置 key）      │
┌───────────────────────────────────┼──────────────────────┼────────────────┐
│  手机                              │                      │                │
│  ┌────────────────────────────┐   │   ┌────────────────┐ │  ┌───────────┐ │
│  │  Hearth App（Kotlin/Compose）   │   │  Termux        │ │  │           │ │
│  │                            │   │   │  phone-dsh 桥  │─┘  │  dsh CLI  │ │
│  │  对话三条路径：             │   │   │ 127.0.0.1:8765 │    │  (Node)   │ │
│  │  A 网关模式 ──────①        │   │   └───────▲────────┘    └─────┬─────┘ │
│  │  B 云端直连模式 ────②──────┼───           │ ③回环 HTTP        │       │
│  │  C Harness 模式 ───③───────┼───────────────┘        （模型在云端、工具在手机）
│  └──────────┬─────────────────┘   │                                        │
│             │ ①HTTPS（Tailscale/局域网/TLS 反代）    │                                        │
└─────────────┼────────────────────────────────────────┼────────────────────────┘
              ▼                                        │ App 也可配「手机侧模型」
   ┌──────────────────────────────────────────┐        │ 走 dsh 的 MCP 反向拿手机能力
   │  家里主机 hearthd（Node/Fastify :8700）   │◄───────┘
   │  SQLite 家庭主库 data/hearth.db           │
   │  Caddy 反代 / Tailscale 私网互联          │
   └──────────────────┬───────────────────────┘
                      │ ⑤OpenAI 兼容调用（按信任区路由选模型）
                      ▼
              家里自部署模型（Ollama 等，可选）＋ 云 API（同上图）
```

**编号即数据流**：

| 流 | 通道 | 协议/鉴权 | 代码位置 |
| --- | --- | --- | --- |
| ① | App ↔ hearthd | HTTPS + 配对 token（Bearer），Tailscale 或局域网 | `core/network/HearthApi.kt`、`gateway/routes/*` |
| ② | App ↔ dashscope | HTTPS + 内置 API key（BuildConfig 注入），SSE 流式 | `core/data/agent/DeviceAgent.kt` |
| ③ | App ↔ phone-dsh | 127.0.0.1:8765 回环 HTTP + 设备 token | `core/data/agent/PhoneHarness.kt`、`apps/phone-dsh/` |
| ④ | dsh ↔ DeepSeek | HTTPS + DEEPSEEK_API_KEY（在 Termux 侧，不进 APK） | `apps/phone-dsh/src/config.ts` |
| ⑤ | hearthd ↔ 模型 | OpenAI 兼容，按信任区路由（隐私规则决定可去哪家） | `packages/model-gateway/`、ADR-0002 |

## 2. App 内部（apps/android，Hilt 分层）

```
┌─────────────────────────────────────────────────────────────────────┐
│  app/  MainActivity · HearthApp(导航壳) · DI(CloudDefaultsModule     │
│        出厂默认云模型：dashscope + qwen3.8-flash + 内置 key)          │
├─────────────────────────────────────────────────────────────────────┤
│  feature/  （Compose 屏幕 + ViewModel，7 个模块）                    │
│  ┌────────┐ ──────┐ ──────────┐ ────────┐ ┌───────┐ ┌─────────┐  │
│  │ today  │ │ chat │ │ reminders│ │ memory │ │ butler│ │settings │  │
│  │ 今天页 │ │对话页│ │ 提醒     │ │ 记忆   │ │ 管家  │ │ +onboard│  │
│  └───┬────┘ └──┬───┘ └──────────┘ └────────┘ └───────┘ │  ing配对 │  │
│      │         │  ★ ChatViewModel：三路径分发在这里     └────┬─────┘  │
│      │         ▼                                            │        │
│      │  route.onDevice? harness? homeWithFallback?          │        │
├──────┼──────────────────────────────────────────────────────┼────────┤
│  core/  （全部经 Hilt 注入）                                 │        │
│  network/ HearthApi(Retrofit,动态baseUrl) ──────────────── 路径A     │
│      │        ConnectionInterceptor·token拦截器·SSE                  │
│  data/  ├ DeviceAgent(云端直连智能体循环:SSE+tool_calls+脱敏) 路径B   │
│         ├ PhoneHarness(127.0.0.1:8765 桥) ──────────────── 路径C     │
│         ├ CloudModelStore(云模型配置:baseUrl/key/model/预算)         │
│         ├ DeviceModelRouter(降级链纯函数 Home→Direct→OnDevice)       │
│         ├ SessionStore(配对态:SignedIn/SignedOut)                    │
│         ├ AppPreferences(DataStore:guestMode默认true=打开即用)       │
│         ├ ondevice/(OnDeviceRuntime SPI·模型目录·基准——接口就绪,    │
│         │          运行时实现与权重未发布 ⇒ 端侧模式尚不存在)         │
│         ├ Room HearthDatabase(offline_op/signal_outbox/reminder缓存) │
│         └ repository/(Chat/Inbox/Butler… 均 Result 风格包网络错误)   │
│  signals/ PrivacyGuard(出网打码:身份证/卡号/secret,已接DeviceAgent)  │
│  model/ designsystem/ ui/ （纯类型·主题·语音输入等共享组件）          │
└─────────────────────────────────────────────────────────────────────┘
```

要点：

- **入口默认访客**：未配对即进 CLOUD 模式对话页（`MainActivity` + `guestMode=true`），底部导航只留「对话」；「连接家里的主机」进配对流，可跳过、双向闭环。
- **路径 B 不依赖家里**：访客会话在 `ChatViewModel.load()` 本地生成 UUID（engine=device），消息目前只在内存——本地持久化是三模式升级 M1 要补的第一块。
- **路径 B 的工具仍来自家里**：`DeviceAgent` 调 `hearth.agentTools()` 拉工具清单，未配对 ⇒ 无工具 ⇒ 纯对话；家里不可达时系统提示词明确告知模型「看不到也不能操作家里数据」。
- **路径 C 需手动配对 Termux 桥**，不随 APK 打包；对话记录与网关模式共用一套 UI。

## 3. 家里 hearthd 内部（apps/hearthd + packages/\*）

```
                 App(路径A) / CLI / MCP 客户端
                          │ Bearer token（scope: api|mcp|engine）
                          ▼
┌─────────────────────────────────────────────────────────────────┐
│ gateway（Fastify :8700, packages/gateway）                       │
│  routes: chat(SSE) · agent(/tools /call,deviceAgentScope门控)    │
│          butler · steward · sync · pairing · notify …            │
│  服务: ConversationService · ReminderScheduler · DeadlineGuard   │
│        Steward · DailyReview · Guardian(出网哨兵) · TaskRunner   │
├─────────────────────────────────────────────────────────────────┤
│ policy（风险分级 auto/confirm/deny）── privacy（脱敏/信任区判定） │
│ mcp-server（38 个家庭工具: matter_/reminder_/memory_/finance_/   │
│             calendar_/weather_/web_fetch_/goal_/plan_…）         │
├─────────────────────────────────────────────────────────────────┤
│ engine（可切换推理引擎: NativeEngine 默认, Hermes/DeepSeek可插拔）│
│ butler（主动智能: 简报·抽取·跟进·冲突·节律·自检·信号摄取）        │
│ goals（章程/能力/目标评估）      notify（ntfy/outbox/扇出推送）   │
├─────────────────────────────────────────────────────────────────┤
│ model-gateway（模型统一注册: 家庭自部署/云API/端侧上报,           │
│                按信任区路由: 私密→本地模型, 一般→qwen按量付费,     │
│                月预算 2000万 token, 用量回收）                    │
├─────────────────────────────────────────────────────────────────┤
│ store（SQLite data/hearth.db: 事务·记忆·提醒·账目·审计·备份）     │
│ scheduler（确定性定时: 简报/跟进/备份）    contracts/（OpenAPI契约）│
└─────────────────────────────────────────────────────────────────┘
```

要点：

- **「Hearth 管家，引擎管想」**：家庭数据与授权都在 store/policy/mcp-server，engine 只是按需调用的推理工人，换引擎不丢资产（ADR-0001）。
- **信任区路由**（ADR-0002）：涉及家人隐私的请求路由到家里自部署模型，一般请求才允许走云 API；隐私规则与 App 侧 `PrivacyGuard` 同源（`contracts/privacy/rules.json`）。
- **手机端智能体的工具门控**（`deviceAgentAllows`）：`deviceAgentScope = off/chat/read/all`，即使 all 也**永不下发**「对外且非只读」工具给直连会话——对外动作只留在家有完整审计的网关模式。

## 4. 存储与真相源

```
手机                                    家里
─────────────────────────────           ─────────────────────────────
DataStore                               data/hearth.db（SQLite, 定期备份
 ├ session(base_url/token/owner)          schemas/ 有迁移记录)
 └ prefs(guestMode/云模型/语音)           ├ 权威: 事务·记忆·提醒·账目·审计
Room HearthDatabase                      └ hearthd 重启不丢
 ├ offline_op(离线操作队列,可重放)
 ├ signal_outbox(信号补传)             Termux
 └ reminder(提醒本地缓存/闹钟)          └ ~/.hearth-phone(桥配置/token)
App 内存: 访客会话消息(★未落盘,M1补)
云 API:  无状态(对话历史由调用方携带)
```

## 5. 三种模式的现状刻度（与升级方案对齐）

| 模式 | 模型 | 工具 | 数据落盘 | 当前状态 |
| --- | --- | --- | --- | --- |
| HOME 网关 | 家里路由 | 38 个家庭工具 | 家里主库 | ✅ 完整 |
| CLOUD 直连 | 手机↔dashscope | 仅当家里可达才有 | 会话**内存态** | ⚠️ 可聊天已真机验证；持久化与本地工具缺（升级 M1/M3） |
| DEVICE 端侧 | 端侧小模型 | — | — | ❌ 仅 SPI 骨架（MNN/LiteRT 实现与权重未发布，升级 M4/M5） |
| （旁路）Harness | Termux dsh↔DeepSeek | dsh 工具集 | Termux 侧 | ✅ 代码就绪，需手动配对，不随 APK |

一句话收束：**当前系统是「家里为主、手机云端直连刚打通、端侧只留了插槽」的形态**；三模式平级的改造路径已在 [THREE_MODE_UPGRADE.md](shengji/THREE_MODE_UPGRADE.md) 排好。
