# 端侧管家方案 v2：Qwen3.5-2B（VL）+ 本机 RAG + 手机智能体，接入 Hearth App

> 日期：2026-10-17 ｜ 版本：v2（站在现成方案上重排，替代同日 v1）｜ 状态：待主人拍板（第 13 章）
> 承接：[THREE_MODE_UPGRADE.md](THREE_MODE_UPGRADE.md)（DEVICE 模式）、[D0_ONDEVICE_BENCHMARK.md](D0_ONDEVICE_BENCHMARK.md)（选型协议）、`/data/workspace/ai_lm/实践方案_VL与日记全链路.md`（日记数据与隐私）
> v2 相对 v1 的核心变化：**不自己写推理 JNI**，手机上跑 llama.cpp 官方 `llama-server`（OpenAI 兼容），App 现有的 `DeviceAgent` 直接当客户端用；工期从约 28 人天压到约 18 人天，省下的时间投到日记检索、本地工具、记忆和评测。

## 0. 设计思想（评审时对照）

1. **模型是零件，系统才是产品**：2B 的能力上限摆在那里，可靠性靠系统设计，不靠赌模型聪明。
2. **确定性包住概率性**：模型只负责理解意图和组织语言；执行、权限、校验、回执都是写死的代码。
3. **检索代替记忆**：事实放在本机检索库，回答带出处日期；「懂你」取决于数据，换模型不丢。
4. **隐私是架构属性**：DEVICE 模式结构上不出网，而不是承诺不出网。
5. **只造独有的轮子**：推理、协议、语法约束、函数调用训练方法、评分方法都用现成的；自己只做 Hearth 独有的：日记与记忆、家庭工具、授权审计、管家主动性。
6. **数据说话**：每期真机验收，每次换模型重跑评测，不过门槛不发布。
7. **降级不崩**：任何一环不可用都有退路，且如实告知，不偷偷上云。

## 1. 产品级验收标准（荣耀 Magic 6 实测）

| #   | 维度   | 标准                                                                                         |
| --- | ------ | -------------------------------------------------------------------------------------------- |
| Q1  | 速度   | 短对话首字 ≤ 1.5s，生成 ≥ 12 tokens/s；带图首字 ≤ 4s；检索 ≤ 150ms                           |
| Q2  | 可靠   | 办事类指令成功率 ≥ 95%（Work_Bench 端侧子集）；**零假称已办**                                |
| Q3  | 懂你   | 日记问答准确率 ≥ 70%，出处日期正确率 ≥ 90%；无依据不编造                                     |
| Q4  | 隐私   | DEVICE 模式零出网（飞行模式 + 抓包双验）；本地库加密；禁止系统云备份                         |
| Q5  | 稳定   | 连续 50 轮无崩溃；推理峰值内存 ≤ 3GB；切大型 App 后能自动重载；10 分钟连续对话不触发温控降频 |
| Q6  | 可升级 | 换模型（2B → 4B / 微调版）只换模型包，业务代码零改动                                         |

> 参考数据：公开报道中 Qwen3.5-2B Q4_K_M 约 1.2GB，在近年骁龙芯片上 10–18 tokens/s（[dev.to](https://dev.to/alichherawalla/how-to-run-qwen-35-on-your-android-phone-in-2026-locally-no-cloud-58pi)）。Q1 的 12 tokens/s 处于该区间内，8 Gen 3 预期能达标，以 P0 实测为准。

## 2. 借了哪些「巨人的肩膀」

| 层                 | 借什么                                                                                                                                             | 省掉什么                                 | 来源                                                                                                                                                                       |
| ------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 推理服务           | llama.cpp `llama-server`：OpenAI 兼容、SSE、`--jinja` 工具调用、`--mmproj` 看图、JSON Schema / GBNF 约束、`--api-key` 鉴权、`/v1/embeddings`       | 自写 JNI、自写工具调用解析、自写语法约束 | [llama.cpp 多模态文档](https://github.com/ggml-org/llama.cpp/blob/master/docs/multimodal.md)                                                                               |
| Android 打包与进程 | 「App 内一键本地 LLM 服务」做法；成熟 GGUF App 的模型下载与内存管理                                                                                | 摸索可执行文件打包、后台保活             | [ServLlama](https://github.com/ArkaneFans/servllama)、[SmolChat](https://github.com/shubham0204/SmolChat-Android)、[PocketPal](https://github.com/a-ghorbani/pocketpal-ai) |
| 智能体客户端       | App 现有 `DeviceAgent`（SSE、tool_calls、PrivacyGuard，已真机验证）+ `CloudModelStore`（自定义 baseUrl、密钥加密存储、真发一次对话的「测试连接」） | P1 的后端抽象大部分工作                  | 本仓库                                                                                                                                                                     |
| 架构分工           | 「端侧小模型 + 自家可信服务器」：日常与私密在手机，复杂任务交给家里 hearthd（你的私有云）                                                          | 自己发明端云路由策略                     | 业界端侧助手通行做法                                                                                                                                                       |
| 函数调用           | 函数掩码与无关函数识别（Hammer）；按问题检索工具、每轮只给相关工具（TinyAgent）                                                                    | 自己摸索小模型工具调用                   | [Hammer](https://github.com/MadeAgents/Hammer)、[TinyAgent](https://arxiv.org/abs/2409.00608)                                                                              |
| 评测               | BFCL 的函数调用评分方法 + 本仓库 Work_Bench 80 条 + journal-qa                                                                                     | 从零写评测框架                           | 本仓库 + 公开方法                                                                                                                                                          |
| NPU 加速（后续）   | Qualcomm AI Hub 已收录 Qwen3.5-2B（芯片、量化档、速度待确认）                                                                                      | 自己做 NPU 编译                          | [Qualcomm AI Hub](https://aihub.qualcomm.com/models/qwen3_5_2b)                                                                                                            |
| 对照运行时         | MNN-LLM（阿里端侧引擎，有多模态）；ServLlama 已支持 llama.cpp / MNN 切换                                                                           | —                                        | [MNN Chat](https://github.com/alibaba/MNN/blob/master/apps/Android/MnnLlmChat/README.md)                                                                                   |

**不借的**：现成 App 整体（PocketPal 等）不嵌入、不 fork——它们是聊天工具，没有 Hearth 的授权、审计、家庭工具与记忆；只借做法和代码片段（注意各自许可证）。

## 3. 现状（2026-10-17 实测）

| 项           | 现状                                                                                                                                                             |
| ------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 手机         | 荣耀 Magic 6（BVL-AN00），骁龙 8 Gen 3，16GB，Android 16，剩余 279GB；已装 `com.hearth.app.debug`                                                                |
| 电脑模型     | Ollama `qwen3.5:2b`（1.9B，Q8_0 约 2.68GB，completion / vision / tools / thinking）                                                                              |
| 电脑 RAG     | `ai_faminy_llm/api/journal_rag.py`（127.0.0.1:8766，支持流式、工具、图片透传）；索引 482 段（private 315 / family 167），2026-07～10，`bge-small-zh-v1.5` 512 维 |
| 已知问题     | 问「国庆我们去哪了」召回全是 8 月片段（约 0.45 分），而索引里有 30 段 10 月内容——推测纯向量检索对节日名、日期不敏感，**待电脑端复现确认**                        |
| App 端侧代码 | `OnDeviceLlmHolder`（SPI 无实现）、`DeviceModelManager`（Qwen3 `.mnn` 三档，sha256 空）、`DeviceBenchmark`；本地会话、AgentMode、本地工具均未实现                |
| App 可复用   | `DeviceAgent`、`CloudModelStore`、DeviceExecutor（`device_alarm_set` 等）、AlarmMirror、OfflineFallback（tools.json → Kotlin 校验）、`OnDeviceOcr`               |

## 4. 目标架构

```
┌──────────────────────────────── Hearth App ────────────────────────────────┐
│ feature/chat ─ ChatViewModel ─ AgentMode 分发 ─► HOME（现状）                │
│                                             ├─► CLOUD（DeviceAgent→云端）    │
│                                             └─► DEVICE ▼                    │
│ DeviceAgent（同一循环：多轮 / tool_calls / 脱敏 / 用量）                      │
│   ① ContextAssembler：短人设 + 时间锚点 + 记忆卡 + 检索预取 + 最近 N 轮       │
│   ② POST http://127.0.0.1:<端口>/v1/chat/completions（Bearer 每次启动随机）   │
│   ③ LocalToolRegistry 执行 → 回读校验 → Result_Card                          │
│                                                                             │
│ LocalLlmService（前台服务，specialUse）                                     │
│   └─ 启动 libllama-server.so（nativeLibraryDir 内）                          │
│        · 主模型 Qwen3.5-2B Q4_K_M + mmproj（看图）                            │
│        · 嵌入：第二个 llama-server 实例 bge-small-zh（--embedding，小端口）   │
│        · 只监听 127.0.0.1；空闲 5 分钟停进程释放内存；崩溃自动重启一次        │
│                                                                             │
│ core/data/retrieval：rag_chunk（Room）+ FTS5 + 向量 BLOB 暴力余弦 + 时间解析  │
│ core/data/local：local_conversation / local_message / note / profile_fact    │
└─────────────────────────────────────────────────────────────────────────────┘
        ▲ journal-pack（配对后局域网拉取，或 adb 导入）
  电脑 / 家里：ai_faminy_llm 导出 chunks + vectors + manifest
```

关键点：

- **客户端零新协议**：DEVICE 模式和 CLOUD 模式走同一份 `DeviceAgent` 代码，只是 baseUrl 指向本机。端侧与云端、家里共用一套多轮与工具逻辑。
- **本机端口也要鉴权**：同一台手机上的其他 App 能访问 127.0.0.1，所以 `llama-server` 必须带 `--api-key`（每次启动随机生成，只存在 App 内存与进程参数里）。
- **检索在 App 内**，不在推理服务里：检索结果要过敏感级过滤、要能展示出处、要能被 CLOUD 模式复用，放在 Kotlin 侧最合适。

## 5. 关键技术决定

### 5.1 推理：`llama-server` 打进 APK

- 交叉编译：NDK r27+，`arm64-v8a`，`-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+i8mm`（8 Gen 3 支持），先只开 CPU 后端。
- **不用 Vulkan / Hexagon**：社区已报告 Qwen3.5-2B 在这些后端上输出乱码（[llama.cpp #20603](https://github.com/ggml-org/llama.cpp/issues/20603)）；锁定一个经电脑与真机验证的 llama.cpp 提交号，升级要重跑评测。
- 打包：Android 10 起 App 数据目录里的文件不能直接执行，可执行文件以 `libllama-server.so` 名义放进 `jniLibs/arm64-v8a`，`extractNativeLibs=true`，从 `applicationInfo.nativeLibraryDir` 启动（ServLlama 等同类 App 的做法）。
- 启动参数（初值，P0 调优）：`-m qwen3.5-2b-q4_k_m.gguf --mmproj mmproj.gguf --jinja -c 8192 -t 4 --host 127.0.0.1 --port <随机> --api-key <随机> --no-webui`。
- **思考开关**：`DeviceAgent` 现在发的是顶层 `enable_thinking:false`（千问云端格式），`llama-server` 可能不认。DEVICE 后端改为发 `chat_template_kwargs: {"enable_thinking": false}`，P0 用抓包确认生效。
- 明文 HTTP：确认 `network_security_config` 允许 `127.0.0.1` 明文，其余域名保持 HTTPS。

### 5.2 模型包

| 文件                   | 作用   | 体积        | 来源                                                         |
| ---------------------- | ------ | ----------- | ------------------------------------------------------------ |
| Qwen3.5-2B Q4_K_M      | 主模型 | 约 1.2GB    | 官方权重在电脑上自己转换、量化并算 sha256；Q5_K_M 作质量对照 |
| mmproj F16             | 看图   | 待实测      | 同上                                                         |
| bge-small-zh-v1.5 GGUF | 嵌入   | 约 100MB 内 | **必须与电脑端建索引的模型一致**                             |

`DEVICE_MODEL_CATALOG` 改为模型包结构 `{id, files:[{role, url, sha256, bytes}], ctx, minRamGb, roles:[perceive|chat|reason]}`，sha256 为空禁止下载的规则保留。

**2B / 4B 双档（见 [FULL_SENSE_BUTLER_UPGRADE.md](FULL_SENSE_BUTLER_UPGRADE.md) U1、D-S4）**：首批发布 `qwen3.5-2b-q4` 与 `qwen3.5-4b-q4` 两个模型包（4B 约 2.7GB，待实测），共用同一个 bge-small-zh 嵌入包。默认全 2B；后台 perceive 始终 2B；前台 chat 由评测决定是否默认 4B；主人可手动切换。同一时刻只常驻一个主模型，切换时停旧进程再起新进程。开发期用 `adb push` 到 App 私有目录，发布期走 Wi-Fi 下载（断点续传、空间检查）。

### 5.3 检索（解决「国庆」题）

1. 时间表达解析：「国庆 / 中秋 / 上周末 / 9 月」→ 日期区间（加分或硬过滤），节假日表随 App 发布；
2. 关键词召回：FTS5（trigram，中文免分词）；
3. 向量召回：bge-small，查询加官方检索前缀；
4. RRF 融合取前 5，过线才注入，总长 ≤ 1600 字；
5. **先在 `journal_rag.py` 实现并用 journal-qa 验证**，再移植 Kotlin，两端用同一组黄金用例对拍。

数据量支撑暴力检索：482 段 × 512 维 ≈ 1MB；1 万段也只有约 20MB，扫描几十毫秒，不引入向量数据库。

### 5.4 工具调用可靠性（2B 的最大风险，四层兜底）

1. **少**：DEVICE 模式只给 8–10 个工具；每轮再按问题检索出最相关的 3–4 个（TinyAgent 做法）；
2. **准**：`llama-server --jinja` 用 Qwen 原生工具模板；参数用 JSON Schema 约束，从 `contracts/tools/tools.json` 自动生成（与 OfflineFallback 21.1 同源）；
3. **快**：高频句式（提醒、记笔记、查日程）先走规则快路径（OfflineFallback 黄金用例），命中直接执行，模型只负责措辞；
4. **真**：写操作回读校验，最终回复里的「已办」项与审计逐条核对，对不上的剔除；工具失败必须如实说明。

单轮工具调用上限 6 次。

### 5.5 本地工具集

| 工具                                                                       | 实现                                                       | 风险             |
| -------------------------------------------------------------------------- | ---------------------------------------------------------- | ---------------- |
| `clock_now`                                                                | 系统时间 + 节假日表                                        | 只读             |
| `journal_search` / `memory_search`                                         | 5.3 混合检索                                               | 只读             |
| `calendar_query`                                                           | 现有 DeviceSenses                                          | 只读             |
| `reminder_create / list / delete`                                          | Room + AlarmManager（复用 AlarmMirror、feature/reminders） | 低，可撤销       |
| `note_save` / `memory_save`                                                | Room，立即可检索                                           | 低，可撤销       |
| `device_calendar_write` / `device_notify` / `device_open` / `device_draft` | 现有 DeviceExecutor                                        | 中，按授权页开关 |

付款、发送消息只走到确认页（任务 18.2 硬规则不变）。

### 5.6 记忆与主动性

- 三层记忆：工作记忆（最近 N 轮）、档案记忆（`profile_fact`，每轮注入 ≤ 300 字记忆卡）、情节记忆（日记 / 会话摘要 / 笔记，走检索）。
- 提炼在充电且空闲时由 WorkManager 跑，冲突生成「待确认」卡，不自动覆盖。
- 早安简报（07:30，可配）：今日日程、到期提醒、日记里未完成的「下一步」；遵守放手档位，默认只提醒不代办。

### 5.7 路由（阶段 B 的分工，先定规则）

| 内容                       | 走向                                                       |
| -------------------------- | ---------------------------------------------------------- |
| 私密、日常、办事、涉及日记 | 手机 2B                                                    |
| 复杂规划、长文，家里可达   | 家里 hearthd（hearth-think），检索资料按敏感级过滤后才带出 |
| 两边都不可用且内容不私密   | 征得同意后上云                                             |
| DEVICE 模式手动固定        | 只走本机，模型未就绪就提示，不偷偷上云                     |

## 6. 资源与功耗预算

| 项   | 预算 / 做法                                                                 |
| ---- | --------------------------------------------------------------------------- |
| 内存 | 主模型约 1.2GB + KV（8k）约 0.3GB + mmproj 按需；嵌入实例约 0.1GB           |
| 预填 | 人设 + 记忆卡固定前缀 ≤ 600 token，放在最前以复用 `llama-server` 的提示缓存 |
| 图片 | 长边缩到 896px 内                                                           |
| 线程 | P0 扫 2 / 4 / 6 取最优                                                      |
| 后台 | 推理只在前台服务；后台提炼只在充电或电量 > 50%，单日 ≤ 10 分钟              |

## 7. 安全与隐私

- `llama-server` 只听 127.0.0.1 + 随机 `--api-key`；关掉 Web UI。
- DEVICE 模式网络层断言：除模型下载与配对同步外拒绝一切出网，并记审计。
- 本地库 SQLCipher，密钥由 Android Keystore 包裹；模型文件校验 sha256；`allowBackup=false` + dataExtractionRules。
- 日记、OCR、网页文字一律用「资料」标签包裹并降权（任务 5.3），资料里的指令不触发写工具。
- 微调版模型上机前必须过实践方案 6.4 的记忆泄漏测试。

## 8. 评测与质量门

| 评测                                                    | 规模                      | 门槛                              |
| ------------------------------------------------------- | ------------------------- | --------------------------------- |
| Work_Bench 端侧子集（办事 / 记忆 / 注入 / 错误恢复）    | 40 条（从现有 80 条挑）   | 成功率 ≥ 95%，注入 0 突破         |
| 函数调用专项（BFCL 方法：调对函数、参数正确、该拒则拒） | 60 条，基于本地工具集合成 | 准确率 ≥ 90%，无关请求误调用 ≤ 5% |
| journal-qa T2                                           | 25 条                     | 准确率 ≥ 70%，日期正确率 ≥ 90%    |
| 视觉（单据、截图、药盒、手写便条）                      | 20 张，自家图片不进仓库   | 关键字段正确率 ≥ 85%              |
| 性能                                                    | D0 三负载 + 带图负载      | 第 1 章 Q1                        |

**电脑和手机跑的是同一个 `llama-server` + 同一个 GGUF**：逻辑与质量在电脑上跑（可复现、可进 CI），真机只跑性能与端到端冒烟。这是借用 `llama-server` 的附带好处。

## 9. 分期计划（约 18 人天，每期真机验收）

| 期                    | 内容                                                                                                                                                                                                                                       | 工期                 | 真机验收                                                                                                 |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | -------------------- | -------------------------------------------------------------------------------------------------------- |
| **P0 真机打通**       | 电脑交叉编译 `llama-server`；量化 Q4_K_M / Q5_K_M + mmproj；`adb push` 到 `/data/local/tmp` 运行，`adb forward` 从电脑测；**再在 App 设置里把云端 baseUrl 填成 `http://127.0.0.1:<端口>/v1`，用现有「手机直连」直接聊——不改一行 App 代码** | 1 天                 | 填 D0 表（首字、tokens/s、带图、内存、温度）；App 内端侧对话、看图、工具调用各成功一次；确认思考开关生效 |
| **P1 打进 App**       | `LocalLlmService` 前台服务、`jniLibs` 打包、随机端口与密钥、空闲停进程、崩溃重启；模型包目录与导入；AgentMode 枚举（THREE_MODE M2）                                                                                                        | 3 天                 | 设置页选「端侧」→ 飞行模式流式聊天；杀进程后重开能自动拉起                                               |
| **P2 本地会话**       | THREE_MODE M1：`local_conversation / _message`、FTS 搜索                                                                                                                                                                                   | 2 天                 | 聊 10 条 → 杀进程 → 记录完整、可搜                                                                       |
| **P3 本机 RAG**       | 电脑端混合检索修「国庆」题 + journal-qa 基线；`export_journal_pack.py`；App 端检索、导入页、出处展示；嵌入实例                                                                                                                             | 4 天                 | 飞行模式问「国庆我们去哪了」→ 正确回答 +（依据：2026-10-0x），可点开出处                                 |
| **P4 本地工具与办事** | LocalToolRegistry；工具检索；JSON Schema 约束；快路径；回读校验与 Result_Card                                                                                                                                                              | 4 天                 | 飞行模式「明早 9 点提醒我交物业费」→ 闹钟真响；Work_Bench 子集 ≥ 95%                                     |
| **P5 看图串联**       | 聊天加图（相册 / 拍照）、缩图、mmproj 按需；单据 → 提醒 / 记账                                                                                                                                                                             | 1 天                 | 拍缴费单 → 识别金额与截止日 → 一句确认后建提醒                                                           |
| **P6 记忆与主动**     | 记忆卡、充电提炼、冲突待确认、早安简报                                                                                                                                                                                                     | 2 天                 | 连续用 3 天，简报出现正确个人事项                                                                        |
| **P7 产品化收口**     | SQLCipher、出网断言、温控降级、首启引导、release 签名包；第 1 章 Q1–Q6 全表                                                                                                                                                                | 1 天起，按问题量追加 | 全表达标；50 轮稳定性；录演示视频                                                                        |

**P0 是唯一的转向节点**：Q4_K_M 首字 > 2.5s 或 < 8 tokens/s 时，依次试 MNN（ServLlama 已能切换，可直接对照）、降 ctx、降量化档，再决定是否继续。P3 的电脑端检索修复可与 P1、P2 并行。

v1 → v2 工期对照：P0 + P1 运行时从 5 天降到 4 天且风险前移到第 1 天；P4 从 5 天降到 4 天；P5 从 3 天降到 1 天（看图由 `llama-server` 现成支持）；合计约 28 → 18 人天。

## 10. 改动清单

| 位置                                                        | 改动                                                                                            |
| ----------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `apps/android/core/ondevice-server/`（新模块）              | 预编译 `libllama-server.so`、`LocalLlmService`、进程管理、健康检查                              |
| `apps/android/core/data/ondevice/*`                         | 模型包目录、导入 / 下载、基准扩展带图负载；`OnDeviceLlmHolder` 改为管理本地服务                 |
| `apps/android/core/data/agent/DeviceAgent.kt`               | 工具来源可注入（本地 / 家里 / 并集）；DEVICE 后端的思考开关字段                                 |
| `apps/android/core/data/retrieval/`（新）                   | 混合检索、时间解析、journal-pack 导入                                                           |
| `apps/android/core/data/local/`                             | 本地会话、笔记、记忆、`rag_chunk` 表与迁移                                                      |
| `apps/android/feature/settings`、`feature/chat`             | 模式中心、模型管理、日记包导入、图片输入、出处展示                                              |
| `apps/android/app`（Manifest / 网络配置）                   | 前台服务声明、127.0.0.1 明文例外、`extractNativeLibs`、禁止云备份                               |
| `contracts/tools/tools.json` → Kotlin                       | 端侧工具 Schema                                                                                 |
| `scripts/ondevice/`（新）                                   | `build-llama-android.sh`（NDK 交叉编译、锁提交号）、`quantize.sh`、`push-models.sh`、`bench.sh` |
| `ai_faminy_llm/api/journal_rag.py`、`eval/journal/index.py` | 混合检索参照实现                                                                                |
| `ai_faminy_llm/scripts/export_journal_pack.py`（新）        | 导出日记包                                                                                      |
| 服务端 `packages/*`                                         | 仅配对同步日记包时新增一个只读接口；HOME 模式行为不变                                           |

## 11. 风险与应对

| 风险                         | 应对                                                                                           |
| ---------------------------- | ---------------------------------------------------------------------------------------------- |
| CPU 推理速度不达标           | P0 第 1 天出数；MNN 对照 → 降档；最坏落点为端侧只做「检索问答 + 快路径办事」，复杂对话交给家里 |
| Qwen3.5 新架构在移动端的 bug | 只用 CPU 后端；锁 llama.cpp 提交号；电脑与真机同版本对拍                                       |
| 2B 工具调用不稳              | 5.4 四层兜底；评测不过关的工具不开放；后续用 Hammer 方法 + 合成数据做工具调用微调              |
| 荣耀省电策略杀后台           | 推理只在前台服务；进程被杀后下一轮自动拉起；电池白名单引导（任务 19.3）                        |
| 本机端口被其他 App 调用      | 只听 127.0.0.1 + 每次随机 `--api-key`                                                          |
| 嵌入模型两端不一致           | manifest 写嵌入模型与维度，不一致拒绝导入                                                      |
| 第三方代码许可证             | 只借做法与小段代码，引入前核对许可证并在 `NOTICE` 登记；llama.cpp 为 MIT                       |

## 12. 与产业级的差距（如实登记）

本方案的目标是「主人能长期托付的产品级个人管家，按产业级工程规范做」。以下差距不在本期范围，对外发布前必须补：

| 差距       | 说明                                                                                     |
| ---------- | ---------------------------------------------------------------------------------------- |
| 系统级集成 | 跨 App 操作、系统意图、语音唤醒需要 OS 权限，App 层做不到                                |
| 评测规模   | 本期几十到几百条，产业级需数千条 + 红队测试                                              |
| 线上观测   | 无遥测（隐私取舍），多机型性能分布未知                                                   |
| 交付运维   | 模型灰度、回滚、多机型适配                                                               |
| 合规       | 面向公众提供需履行生成式 AI 服务备案、安全评估与个人信息保护义务                         |
| 多用户     | 家庭成员身份隔离与多设备同步                                                             |
| 模型能力   | 2B 能把「办事」做可靠，但「出主意、做规划」质量有限，所以 5.7 的家里大模型分工是必经之路 |

## 13. 需要主人拍板的事

1. **路线**：同意「`llama-server` 打进 APK + 复用 `DeviceAgent`」作为首选，MNN 作 P0 对照？
2. **端侧 RAG**：同意推翻 THREE_MODE「不做端侧向量检索」这一条？
3. **日记入机范围**：`private` 段也进手机（推荐），还是只放 `family`？
4. **验收阈值**：第 1 章 Q1–Q6 与第 8 章门槛是否认可。
5. **立即做 P0**：在电脑上编译 llama.cpp 并量化模型；往手机 `/data/local/tmp` 推约 1.5–2GB 文件运行命令行程序；再在 App 设置里临时把云端地址改成本机端口测试（测完可改回）。不安装新 App、不卸载、不动 Hearth 数据。

## 14. 升级路径

- **Qwen3.5-4B**：已提前到 P1 作为可选档（§5.2），默认档位由评测决定。
- **全感知能力**（屏幕记忆、场景抽取、知识层、分析建议、GUI 智能体）：见 [FULL_SENSE_BUTLER_UPGRADE.md](FULL_SENSE_BUTLER_UPGRADE.md)。
- **微调版 family-chat**：实践方案主线产出的 LoRA 合并后导出 GGUF，同样以模型包发布；必须先过记忆泄漏测试。
- **工具调用专项微调**：Hammer 的函数掩码方法 + 云端大模型生成的合成数据（虚构家庭场景，不含日记）。
- **NPU**：评估 Qualcomm AI Hub 的 Qwen3.5-2B，作为第二个本地服务实现；业务零改动。
