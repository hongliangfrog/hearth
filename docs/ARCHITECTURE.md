# 家庭智能管家「Hearth」架构方案

> 版本：v4.5 ｜ 日期：2026-10-06
> 变更：v4 以最终目标“全面接管，或与我共同管理我和家庭的全部事务”校准方案。新增分级授权、事务模型、家庭档案、后台任务、问责与延续机制。第一阶段仍然保持轻量，这些新能力先落为数据结构和接口。
> v4.1：参考 Today（个人 AI 助理 App）的产品形态，调整客户端结构（以“今天”页为首页），新增例行任务（Routine）、情境信号（Signal）、记忆可视化与确认机制，详见第 20 章。
> v4.2：参考 Meta Muse 的安全设计与暴露出的问题，新增出网哨兵（引擎进程断网）、本机接口强制鉴权、目标（Goal）层、确认疲劳治理、“计划中”预告，详见第 21 章。
> v4.3：模型层改为三类来源统一注册：家庭自部署（含家中其他电脑）、云端 API、手机端侧。按信任区路由，新增推理调度与端侧离线能力，详见第 12 章。
> v4.4：明确编程语言、主流框架与工程规范，全部采用业界标准选型，并用 OpenAPI 作为跨语言契约，详见第 16 章。
> v4.5：手机模型路径统一为三模式口径（网关默认 / 直连显式开启 / 兜底自动降级），直连用量并入月度预算；§12.5 改写。见 docs/shengji/UPGRADE_REQUIREMENTS.md。
> 保留 v3 的可切换引擎架构：默认 Hermes，支持 DeepSeek Harness，可扩展到其他框架。
> 底线不变：数据全部本地；模型本地/云端可切换；新能力靠加模块，不改内核。

---

## 0. 目标校准：v3 离“接管”还差什么

v3 本质上是一个“听话的助理”：你说，它做。要走到“接管”，关键不在于更聪明的模型，而在于**授权、事务、问责**三件事。这三件如果不在第一天的数据结构里留好，后期就要大改。

| 接管需要的能力 | v3 状态                        | v4 调整                                                      | 第一阶段成本                        |
| -------------- | ------------------------------ | ------------------------------------------------------------ | ----------------------------------- |
| 分级授权       | 工具静态标注 auto/confirm/deny | 策略引擎：按领域、金额、对象、来源决策，可按信任逐步放开     | 1 个模块 + 1 张表，默认规则等同 v3  |
| 事务模型       | 只有提醒                       | 事务（Matter）：有状态、期限、负责人、关联文档的长期事项     | 1 张表                              |
| 主动工作       | 只有对话驱动                   | 引擎支持后台任务（定时/事件触发），由 Hearth 编排            | 适配器多 1 个方法                   |
| 对外行动       | 无                             | Connector 接口 + 凭据保险库；没有 API 的场景走“准备好交给人” | 只定义接口                          |
| 家庭成员       | 单用户，表里有 `owner_id`      | household + member + 可见性，现在就建表                      | 2 张表                              |
| 知识归属       | 较依赖 Hermes 自带记忆         | 家庭档案与办事流程（Playbook）归 Hearth 所有，不依赖具体引擎 | 启用已预留的 `entity` 表 + 一个目录 |
| 问责           | 审计表                         | 行动账本（支持撤销）+ 每日汇报 + 一键暂停                    | 小                                  |
| 可靠性         | 未专门设计                     | 确定性调度 + 逐级升级提醒 + 主机失联告警                     | 小                                  |
| 延续性         | 无                             | 第二管理员 + 紧急恢复包                                      | 一份文档 + 一把恢复密钥             |

以下仍然**推迟**，避免重回过度设计：多专家智能体、向量检索、复杂知识图谱、技能自动生成并自动上线、模型微调。

---

## 1. 目标形态：四级自主

| 级别 | 角色 | 行为                           | 例子                                       |
| ---- | ---- | ------------------------------ | ------------------------------------------ |
| L1   | 助理 | 记录、提醒、回答               | “电费单记一下”                             |
| L2   | 参谋 | 主动发现、提议、起草，由人执行 | “车险下月到期，三家报价对比如下，续哪家？” |
| L3   | 代办 | 在授权范围内执行，事后汇报     | “已按惯例续保 3,280 元，保单已归档”        |
| L4   | 管家 | 托管整个领域，只上报例外       | 日用品补货全权处理，月底给汇总             |

规则：

- **按领域独立升级**。日程可以到 L4，财务可以长期停在 L2。
- **升级看数据，由你批准**。系统按领域统计提议采纳率、修改率、撤销率，达标时建议升级。智能体没有任何修改自身授权的工具。
- **随时降级**。一句话或设置页一键降级；发生撤销，或你表示不满时，自动降一级。
- **有些事永远由人来做**：银行转账、签合同、政务实名核验、医疗决定。这些要么需要本人意志，要么需要身份核验。智能体在这些事上的最高形态是**交接（Handoff）**：把材料、表单、步骤全部准备好，一键交给你，完成后核对并结案。

“共管”和“接管”用的是同一套机制，区别只在各领域的授权级别。

---

## 2. 总体架构

**Hearth 管“家”，引擎管“想”。** 长期事务的状态、授权、家庭知识都存在 Hearth。智能体引擎是按需调用的推理工人，既负责对话，也执行后台任务。所以换引擎不会丢失任何家庭资产。

与引擎之间的三个通用边界（沿用 v3）：

| 边界      | 协议               | 作用                                                                         |
| --------- | ------------------ | ---------------------------------------------------------------------------- |
| 工具      | MCP                | Hearth 把所有家庭能力做成一个 MCP Server，Hermes 和 dsh 都原生支持           |
| 模型      | OpenAI 兼容接口    | 所有引擎的模型都指向 Hearth 的模型网关，隐私守卫和路由都在这里，引擎绕不过去 |
| 对话/任务 | AgentEngine 适配器 | 手机、网页和调度器只与 Hearth 通信，不直接接触引擎                           |

```text
  手机 PWA / 网页 / (后期)原生 App          定时器 / 外部事件(邮件、HA…)
                │ /api/v1                              │
                ▼                                      ▼
 ┌──────────────────────────────── Hearth ─────────────────────────────────┐
 │  Gateway ─────────────┐                ┌──── Orchestrator（事务编排）     │
 │                       ▼                ▼                                 │
 │               EngineRegistry ─┬─ HermesAdapter ─────► Hermes Agent（默认）│
 │                               ├─ DshAdapter    ─────► DeepSeek Harness   │
 │                               └─ 未来适配器     ─────► 其他框架           │
 │                                                          │ 工具   │ 模型  │
 │  Hearth MCP Server ◄─────────────────────────────────────┘        │      │
 │     └─ 每次写操作 → PolicyEngine（授权决策）→ 执行 / 确认 / 交接 / 拒绝     │
 │                      └─ 行动账本（可撤销）                          │      │
 │     └─ Connectors（邮件/日历/HA…，P2 起）+ Vault（凭据，模型不可见）  │      │
 │                                                                    │      │
 │  Model Gateway（隐私守卫 + 路由 + 出网审计） ◄──────────────────────┘      │
 │        ├─► Ollama（本地）   └─► DeepSeek API（云端，可关闭）              │
 │                                                                          │
 │  数据：hearth.db（家庭档案·事务·账目·文档·记忆·账本） + files/           │
 │  调度器（确定性）· 通知（ntfy，按成员分主题）· 每日汇报 · 一键暂停        │
 └──────────────────────────────────────────────────────────────────────────┘
```

依据已查阅的官方文档：Hermes 支持 `mcp_servers` 配置外部 MCP、任意 OpenAI 兼容模型提供方，并有 API Server（默认端口 8642，提供 Chat Completions / Responses / Runs / Jobs 等端点和 SSE）；dsh 自带 `dsh-mcp-client`，`ctx.llm` 可接 OpenAI 兼容提供方，并有 `sdk`（JSON-RPC）和 `headless` 两种运行模式。具体参数以你本机的版本为准，需要在 P0 实测。

---

## 3. 模块划分

| 模块                    | 职责                                                       | 阶段                     |
| ----------------------- | ---------------------------------------------------------- | ------------------------ |
| Gateway                 | `/api/v1`：鉴权、会话、流式、上传、确认、交接              | P1                       |
| EngineRegistry + 适配器 | 注册、选择、健康检查、切换引擎                             | P0 Hermes，P1 dsh        |
| Hearth MCP Server       | 全部家庭工具，每次写操作都经过 PolicyEngine                | P0                       |
| **PolicyEngine**        | 授权决策：允许 / 确认 / 交接 / 拒绝                        | P1 默认规则，P3 授权规则 |
| **Orchestrator**        | 事务状态机、后台任务派发、升级提醒                         | P1 基础，P2 完整         |
| Model Gateway           | 模型注册表 + 隐私守卫 + 按信任区路由 + 推理调度 + 出网审计 | P0 基础，P1 调度         |
| 端侧推理（安卓）        | 离线兜底、离线记录、语音识别                               | P2                       |
| **行动账本**            | 记录每次写操作及撤销方式                                   | P1                       |
| **Connectors + Vault**  | 对外连接器与凭据保险库                                     | P2 起                    |
| 调度与通知              | 确定性调度；ntfy 按成员推送                                | P1                       |
| 存储                    | SQLite + 文件目录                                          | P0                       |

技术栈：服务端和 Web 用 TypeScript（Node.js LTS），安卓用 Kotlin，Python 只用于可选的 AI 处理服务。完整说明见第 16 章。引擎是独立进程，用什么语言不影响 Hearth。

---

## 4. 引擎适配层

```ts
// packages/engine/src/types.ts

export interface EngineCapabilities {
  streaming: boolean;
  toolEvents: boolean;
  cancel: boolean;
  backgroundTasks: boolean; // 能否无人值守执行任务
  nativeMemory: boolean;
  nativeSkills: boolean;
  multimodalInput: boolean;
}

export type EngineEvent =
  | { type: 'text'; delta: string }
  | { type: 'tool_call'; id: string; name: string; args: unknown }
  | { type: 'tool_result'; id: string; ok: boolean; summary?: string }
  | { type: 'done'; usage?: { inputTokens: number; outputTokens: number } }
  | { type: 'error'; code: string; message: string; retryable: boolean };

/** 请求来源：交给 PolicyEngine 判断风险。后台和外部内容触发的操作更严格 */
export type Origin = 'user' | 'schedule' | 'event' | 'untrusted_content';

export interface EngineInput {
  text: string;
  attachments?: { fileId: string; mime: string }[];
  context?: string; // Hearth 注入：相关记忆、档案、Playbook
}

export interface AgentEngine {
  readonly id: string;
  capabilities(): EngineCapabilities;
  health(): Promise<{ ok: boolean; detail?: string }>;
  verifyProvisioning(): Promise<ProvisioningReport>; // MCP 与模型是否都指向 Hearth

  // 对话
  createSession(opts: { memberId: string }): Promise<{ engineSessionId: string }>;
  send(
    engineSessionId: string,
    input: EngineInput,
    signal: AbortSignal,
  ): AsyncIterable<EngineEvent>;

  // 后台任务：由 Orchestrator 调用，处理某个事务的下一步
  runTask?(
    task: {
      memberId: string; // 代表哪位成员执行，继承其权限
      matterId?: string;
      origin: Origin;
      input: EngineInput;
      deadlineMs: number;
    },
    signal: AbortSignal,
  ): AsyncIterable<EngineEvent>;
}
```

| 引擎              | 对话                   | 后台任务                               | 状态  |
| ----------------- | ---------------------- | -------------------------------------- | ----- |
| Hermes（默认）    | API Server + SSE       | Runs/Jobs 端点，或每个任务新建一个会话 | P0/P1 |
| DeepSeek Harness  | `sdk` profile JSON-RPC | `headless` profile                     | P1    |
| 其他（Mastra 等） | 新写一个适配器         | 同左                                   | 预留  |

切换规则（沿用 v3）：会话创建时绑定引擎，切换默认引擎只影响新会话；后台任务使用配置中的 `engine.background`（可以与对话引擎不同）；启用引擎前必须通过 `verifyProvisioning()`；每个引擎都要跑通 `evals/smoke.yaml`。

后台任务不使用引擎自带的定时任务（例如 Hermes Jobs 的调度功能）。定时由 Hearth 负责，只把“执行这一步”交给引擎。这样换引擎后，定时和提醒都不会丢。

---

## 5. 授权与策略（PolicyEngine）

这是“接管”的核心。所有写操作在执行前都要调用它。

```ts
interface ActionContext {
  memberId: string; // 代表谁
  origin: Origin;
  domain: string; // finance / calendar / home ...
  action: string; // finance.pay_bill
  external: boolean; // 是否影响家庭之外（发邮件、付款、预约）
  reversible: boolean;
  amount?: { value: number; currency: string };
  counterparty?: string; // 收件人 / 收款方 / 商家
  sensitivity: 'public' | 'private' | 'secret';
}

type Decision =
  | { kind: 'allow'; grantId?: string }
  | { kind: 'confirm'; reason: string } // 推送确认卡片
  | { kind: 'handoff'; reason: string } // 生成交接卡片，由人完成
  | { kind: 'deny'; reason: string };

interface PolicyEngine {
  decide(ctx: ActionContext): Promise<Decision>;
}
```

决策分三层，从上到下优先：

1. **硬规则（写在代码里，智能体无法修改）**
   - 全局暂停开关打开时，所有写操作都转为 `confirm`。
   - `origin = untrusted_content`（例如由邮件内容触发）时，所有对外操作至少需要 `confirm`。
   - 付款、转账：P3 之前一律 `deny` 或 `handoff`；之后只能在授权额度内，且收款方必须在白名单中。
   - 不存在任何可以修改授权、策略或隐私规则的工具。
2. **授权规则（Grant，由你设置）**：例如“物业费、水电燃气，每笔 ≤ 500 元，收款方在白名单内，允许代办，有效期一年”。
3. **默认规则**：等同 v3 的静态风险标注（只读和可撤销的本地写入 → allow；删除和对外操作 → confirm）。

```sql
grant(id, household_id, grantor_member_id, domain, actions_json,
      limit_per_txn, limit_per_month, counterparty_allowlist_json,
      level,            -- L1..L4
      max_uses, used_count,   -- 可空；max_uses=1 表示“仅限本次”
      expires_at, revoked_at, created_at)
```

P1 时 `grant` 表为空，只有默认规则生效，成本与 v3 相同。以后每放开一级授权，就是往这张表加一行，代码不用改。

信任统计（P3）：按领域统计 `提议数 / 原样采纳 / 修改后采纳 / 拒绝 / 撤销`，在设置页展示，达到阈值时给出升级建议。

---

## 6. 事务模型（Matter）

“管理家庭事务”的基本单位不是一条提醒，而是**一件事**：有开始、有进展、有期限、有结果。

```sql
matter(id, household_id, title, domain, type,
       status,            -- open | waiting_me | waiting_other | done | cancelled
       owner,             -- member:<id> | agent
       due_at, next_action_at, next_action,
       template_id, goal_id,      -- goal_id 可空，P2 目标层使用
       created_at, closed_at)
matter_link(matter_id, kind, ref_id)          -- 关联文档、账目、实体、会话、提醒
matter_log(id, matter_id, ts, actor, note)    -- 进展记录

obligation_template(id, household_id, title, domain, rrule, lead_days,
                    playbook_ref, default_owner, active)
-- 例：车辆年检、车险续保、物业费、年度体检、证件换发、孩子开学缴费
```

示例：车险续保

```text
模板（每年 X 月，提前 30 天）→ 生成事务「2027 车险续保」，负责人：agent，状态 open
 T-30  后台任务：取出去年保单和车辆档案，按 Playbook 整理续保要点 → 提议（L2）
 T-7   仍未决定 → 提醒你
 T-2   仍未决定 → 高优先级推送；同时通知第二成员（如已设置）
 你选定方案 → 付款走交接（handoff）→ 你完成付款 → 上传新保单 → 智能体归档、结案、设好明年的模板
```

原则：

- **调度是确定性的**：由调度器扫描 `next_action_at`，不依赖大模型“记得”。大模型不可用时，提醒照样按模板文本发出。
- **逐级升级**：提议 → 提醒 → 强提醒 → 通知其他成员，每级的时间点写在模板里。
- 冲突处理：两位家庭成员意见不一致时，由事务负责人决定，智能体不做裁决。

P1 实现 `matter` + `matter_link` + 提醒联动；模板、后台任务和升级链放在 P2。

---

## 7. 家庭档案与办事流程（知识归属）

换引擎不能丢掉“它对这个家的了解”，也不能丢掉“它学会的办事方法”。这两样都归 Hearth 所有。

**家庭档案**：启用 v3 中预留的 `entity` 表，先只管理以下几类：

| 类型        | 例子                         | 不存的内容                 |
| ----------- | ---------------------------- | -------------------------- |
| person      | 家庭成员、常联系的亲友、医生 | —                          |
| asset       | 房、车、主要家电             | —                          |
| account     | 银行卡、水电燃气户号、宽带   | 密码与完整卡号（放 Vault） |
| policy      | 保单、合同、保修             | —                          |
| institution | 医院、学校、物业、保险公司   | —                          |

关系先用一张简单的 `relation(src, rel, dst)` 表，不做图数据库。

**Playbook（办事流程）**：`playbooks/<domain>/<name>.md`，用 Markdown 写“这件事在我家怎么办”，例如车险续保要比较哪些项、常用哪家、什么情况要找我。

- 由 Hearth 管理，有版本号，修改需要你审核。
- 执行相关事务时，作为上下文注入给引擎。
- Hermes 自学的技能可以导出成 Playbook 草稿，经你审核后转正。这样既用上了 Hermes 的学习能力，换引擎时经验也不会丢。

---

## 8. 对外行动（Connectors）

接管家庭事务，迟早要对外行动：收发邮件、改日历、控制家电、网上办事。

```ts
interface Connector {
  id: string; // email / caldav / home-assistant / browser ...
  capabilities(): string[];
  read?(query: unknown): Promise<unknown>; // 读来的内容一律标记为 untrusted_content
  act?(action: ConnectorAction): Promise<ConnectorResult>; // 必须先经过 PolicyEngine
}

interface Vault {
  put(ref: string, secret: string): Promise<void>;
  use<T>(ref: string, fn: (secret: string) => Promise<T>): Promise<T>; // 凭据只在连接器内部使用
}
```

- 模型只能看到凭据的引用名，看不到内容。
- 优先顺序：P2 邮件（只读 + 草稿，发送需确认）、日历、Home Assistant；P3 评估浏览器自动化（用于没有 API 的网站，在沙箱中运行，全程需确认）；安卓原生 App 可以提供通知读取、短信读取（需显式授权）。
- 国内很多银行、政务、缴费渠道没有开放接口，所以**交接（Handoff）是一等公民**，不是失败时的兜底：

```text
HandoffCard { 事务, 要做什么, 为什么, 预填信息, 入口链接/路径, 核对清单, 截止时间 }
你完成 → 点“已完成”并上传凭证（或由邮件、短信回执自动核对）→ 事务推进
```

---

## 9. 问责与可控

智能体替你做的事越多，越需要随时能看清、能撤回、能喊停。

- **行动账本**：每次写操作记录执行者、来源、使用的授权、变更前后的内容，以及撤销方式和撤销期限。
  ```sql
  action_ledger(id, ts, household_id, member_id, engine_id, origin, matter_id,
                action, target, grant_id, decision, before_json, after_json,
                undo_op_json, undo_until, undone_at)
  ```
- **一键撤销**：本地写操作都可撤销；对外操作能撤回的（例如删除日历邀请）标注出来，不能撤回的在执行前就要求确认或走交接。
- **每日汇报**（固定时间推送）：今天我做了什么 / 等你决定的 / 快到期的 / 出网记录摘要。
- **一键暂停**：手机上一个开关，所有写操作立即转为需要确认。
- **可解释**：每项操作都能追溯到触发它的会话、事务和 Playbook。

---

## 10. 家庭成员

现在就建表，P2 再开放给家人使用。

```sql
household(id, name, created_at)
member(id, household_id, name, role,       -- admin | adult | teen | child | elder
       notify_topic, created_at)
-- 所有业务表：household_id + owner_member_id + visibility（private | household | group:<id>）
```

- 智能体永远**代表某一位成员**行动，继承该成员的权限。不存在超级账户。
- 授权按授权人区分：你授权的范围只对你的事务生效。
- 每位成员有自己的推送主题（ntfy），可以收到分配给自己的提醒和交接卡片。
- 私密数据（例如某位成员的健康记录）默认 `private`，其他成员和代表其他成员的智能体都看不到。

---

## 11. 可靠性与延续性

家庭事务一旦漏掉会有真实代价（罚款、断保、错过报名），这部分比功能更重要。

| 项           | 做法                                                                                   | 阶段 |
| ------------ | -------------------------------------------------------------------------------------- | ---- |
| 确定性调度   | 提醒与升级链不依赖大模型                                                               | P1   |
| 主机失联告警 | 另一台常开设备（路由器、NAS 或树莓派）运行一个简单看门狗，主机心跳中断就通过 ntfy 告警 | P1   |
| 断电         | UPS + 来电自动开机 + 服务自动恢复                                                      | P1   |
| 备份         | restic 加密备份：本地第二块盘 + NAS，外加加密的异地副本；每月恢复验证                  | P1   |
| 第二管理员   | 配偶或其他可信家人拥有管理员身份                                                       | P2   |
| 紧急恢复包   | 打印的恢复密钥 + 一页恢复步骤，放进家里的保险柜，或交给可信家人保管                    | P1   |
| 紧急访问     | 管理员连续 N 天无响应时，第二管理员在等待期满后获得完整访问权限                        | P3   |

你是这个系统唯一的维护者时，你本人就是单点故障。紧急恢复包的成本很低，但很重要。

---

## 12. 模型层：家庭自部署 / 云端 API / 手机端侧

### 12.1 三类模型来源

| 来源             | 例子                                                                                       | 信任区                                    | 典型用途                                           |
| ---------------- | ------------------------------------------------------------------------------------------ | ----------------------------------------- | -------------------------------------------------- |
| **家庭自部署**   | 主机本身的 Ollama；家里另一台带显卡的电脑上的 Ollama / llama.cpp server / vLLM / LM Studio | `home`                                    | 主力：对话、后台任务、记忆抽取、文档理解           |
| **自有远程部署** | 你自己租的 GPU 云服务器上跑的开源模型                                                      | `self_remote`（可配置视为 home 或 cloud） | 家里显卡不够时的补充                               |
| **云端 API**     | DeepSeek 等 OpenAI 兼容接口                                                                | `cloud`                                   | 通用知识、复杂推理（只处理 public 或脱敏后的内容） |
| **手机端侧**     | 安卓 App 内置 0.5B~4B 量化模型（MNN-LLM / llama.cpp / LiteRT-LM）                          | `device`                                  | 离线兜底、语音识别、意图预分类、出网前脱敏         |

说明：

- 家庭里的“主机”和“跑模型的电脑”可以是同一台，也可以不同。Hearth 主机需要常开，模型电脑可以按需开机。模型电脑离线时，自动回退到其他来源。
- 敏感度规则按**信任区**判定，而不是按“本地 / 云端”两个词：`private` 允许进入 `home` 和 `device`；`self_remote` 默认按 `cloud` 处理，你可以在设置里显式提升为 `home`（前提是你确认那台服务器由你完全控制，并且链路加密）。

| 敏感级别 | home       | device     | self_remote        | cloud                  |
| -------- | ---------- | ---------- | ------------------ | ---------------------- |
| public   | ✓          | ✓          | ✓                  | ✓                      |
| private  | ✓          | ✓          | 默认 ✗，可显式开启 | ✗（P2 起可脱敏后出网） |
| secret   | 模型不可见 | 模型不可见 | ✗                  | ✗                      |

### 12.2 统一的模型注册表

所有来源都用同一种描述注册，路由层不关心它具体是 Ollama、vLLM 还是云端 API。

```yaml
# config/models.yaml（示例）
providers:
  - id: hub-ollama
    kind: openai_compatible
    base_url: http://127.0.0.1:11434/v1
    zone: home
  - id: gpu-pc
    kind: openai_compatible
    base_url: http://gpu-pc.lan:8000/v1     # 家里另一台电脑，走局域网或 Tailscale
    zone: home
    auth: { token_ref: vault:gpu-pc }
    wake_on_lan: { mac: "AA:BB:CC:DD:EE:FF" } # 可选：需要时唤醒
  - id: deepseek
    kind: openai_compatible
    base_url: https://api.deepseek.com/v1
    zone: cloud
    auth: { token_ref: vault:deepseek }
    budget: { monthly_cny: 100 }

models:
  - id: chat-big      # 家里显卡上的主力模型
    provider: gpu-pc
    name: <按显卡实测选型>
    caps: { tools: true, vision: false, ctx: 32768 }
    tier: smart
  - id: chat-small    # 主机 CPU / 小显卡上的备用模型
    provider: hub-ollama
    name: <7B~8B 量化>
    caps: { tools: true, vision: false, ctx: 16384 }
    tier: fast
  - id: vision-local
    provider: hub-ollama
    name: <本地多模态模型>
    caps: { tools: false, vision: true }
  - id: cloud-reasoner
    provider: deepseek
    name: <DeepSeek 当前型号>
    caps: { tools: true, vision: false, ctx: 128000 }
    tier: smart

aliases:              # 引擎只看到这几个虚拟模型名
  hearth-auto:  { prefer: [chat-big, chat-small, cloud-reasoner] }
  hearth-local: { prefer: [chat-big, chat-small] }
  hearth-fast:  { prefer: [chat-small, chat-big] }
  hearth-vision:{ prefer: [vision-local] }
```

- 本地推理引擎几乎都提供 OpenAI 兼容接口（Ollama、llama.cpp server、vLLM、LM Studio），所以 `openai_compatible` 一种类型就能覆盖大部分情况。以后遇到不兼容的来源，再加一种 `kind`。
- 每个模型声明能力（是否支持工具调用、视觉、上下文长度）。路由时先过滤掉不满足请求的模型，比如带图片的请求只会进支持视觉的模型。
- 型号不写死在代码里，换模型只需要改配置。

### 12.3 路由决策

```text
请求（来自引擎或手机）
 1. PrivacyGuard.inspect → 敏感级别
 2. 按信任区过滤：去掉不允许承载该级别的来源
 3. 按能力过滤：工具调用、视觉、上下文长度
 4. 按别名偏好排序，跳过不健康或超出预算的来源
 5. 调度：进入对应优先级队列（见 12.4）
 6. 转发；失败则按顺序尝试下一个
 7. 全部失败：private 请求返回“本地模型暂不可用”，不会降级到 cloud
 8. 审计：来源、模型、信任区、敏感级别、token、耗时
```

健康检查：每 30 秒探测各来源；家里的模型电脑关机时标记为不可用，下次请求时如果配置了网络唤醒，就先尝试唤醒，等待期间用备用模型回复。

### 12.4 推理调度（家里只有一两块显卡）

对话、后台任务、记忆抽取、文档识别会抢同一块显卡，所以模型网关里按来源（provider）设优先级队列：

| 优先级              | 请求类型                     | 策略                       |
| ------------------- | ---------------------------- | -------------------------- |
| P0 交互             | 你正在对话、确认卡片生成     | 立即执行，可以抢占后台任务 |
| P1 有期限的后台任务 | 晨间简报、即将到期的事务     | 截止时间前完成即可         |
| P2 批处理           | 记忆抽取、文档 OCR、索引重建 | 空闲时执行，夜间集中跑     |

另外按请求类型设置 token 上限和超时，防止单个后台任务长时间占用显卡。

### 12.5 手机端侧模型

手机上跑不了 Hermes 这样的完整智能体，也不需要。端侧模型只做四件事：

| 用途           | 说明                                                                                                                   | 阶段 |
| -------------- | ---------------------------------------------------------------------------------------------------------------------- | ---- |
| **离线兜底**   | 连不上家里主机时（例如在外面、主机维护中），用端侧小模型回答，可以查本地加密缓存里的近期数据（日程、提醒、最近的账目） | P2   |
| **离线记录**   | 离线时说“记一笔 35 元午饭”，端侧模型解析成结构化操作，放进待同步队列；联网后交给主机，照常经过授权模块                 | P2   |
| **语音识别**   | 端侧流式语音转文字，音频不离开手机                                                                                     | P2   |
| **出网前脱敏** | 手机直连云端的场景（见下）下，先在本机做敏感检测和打码                                                                 | P3   |

规则（v4.5 口径统一，docs/shengji/UPGRADE_REQUIREMENTS.md C-0。旧版“手机原则上不直连”已按实际实现升级为三模式）：

**手机模型路径三模式**：

| 模式                 | 何时用                           | 模型                             | 工具                           | 隐私                                        |
| -------------------- | -------------------------------- | -------------------------------- | ------------------------------ | ------------------------------------------- |
| 网关模式（默认）     | 主机可达                         | 主机网关按信任区路由             | 全部 MCP 工具                  | 现有信任区路由 + 出网审计                   |
| 直连模式（显式开启） | 用户在手机上开启「手机直连云端」 | 用户自配 OpenAI 兼容 API         | 工具定义由主机下发，执行回主机 | 端侧隐私守卫（secret 级拦截）+ 出网记录回传 |
| 兜底自动切换         | 主机不可达时自动触发             | 直连云端 → 端侧模型 → 纯离线记录 | 逐级降级                       | 同直连                                      |

- **直连是能力不是默认路径**：开启需用户显式同意，直连会话在 UI 上常驻「云端」标识，出网记录可查、可审计。
- 无论哪条路径，**授权（PolicyEngine）、审计、预算的裁决权都在家里主机**；直连用量经 `POST /api/v1/usage/device` 回传，计入全家月度预算，超额自动降级端侧。
- 端侧模型**只读缓存、只写队列**，不直接执行任何写操作；所有写操作由主机上的授权模块决定。
- 端侧推理库的选型（MNN-LLM、llama.cpp、LiteRT-LM）按目标机型实测决定（升级需求 D-0），接口层用 `OnDeviceLlm` 抽象隔开；运行时实现经 ServiceLoader 注册，App 主工程不依赖任何推理库。
- 端侧能力依赖**原生安卓 App**。PWA 基本做不到可用的端侧推理，所以这部分跟随原生 App 落地。

```kotlin
// apps/android：端侧推理抽象（示意）
interface OnDeviceLlm {
    val modelId: String
    suspend fun isReady(): Boolean
    fun generate(prompt: String, maxTokens: Int): Flow<String>
}
// 实现：MnnLlm / LlamaCppLlm / LiteRtLlm，按机型选择
```

### 12.6 接管场景的补充

- 虚拟模型名（`hearth-auto` / `hearth-local` / `hearth-fast` / `hearth-vision`）见 12.2。引擎只配置虚拟名，不知道背后实际是哪个模型。
- **后台任务默认 `hearth-local`**：无人值守的任务更容易接触大量个人数据，也没有人在旁边监督。
- **引擎自带的终端、文件、浏览器工具默认关闭**，第一阶段只开放 Hearth MCP 工具。
- 引擎的 API 只监听 `127.0.0.1`，**并且必须鉴权**（见 21.3）：只监听本机不等于安全，本机上的其他程序同样能访问。
- 引擎进程默认断网，只能访问 Hearth 的模型网关和 MCP Server（见 21.2）。
- 取舍：个人事务只走本地模型，回答质量受本地模型能力限制。后期可以通过 `PrivacyGuard.redact()` 把脱敏后的内容交给云端模型。

---

## 13. 工具清单与领域路线

**P0/P1 工具（Hearth MCP）**

| 组   | 工具                                                  |
| ---- | ----------------------------------------------------- |
| 事务 | `matter.create / update / list / close`、`matter.log` |
| 提醒 | `reminder.create / list / update / delete`            |
| 记账 | `finance.add_txn / query / summary / delete_txn`      |
| 文档 | `doc.ingest / search / get`                           |
| 档案 | `profile.get / upsert`（entity/relation）             |
| 记忆 | `memory.save / search / delete`                       |
| 交接 | `handoff.create`                                      |

每个工具的风险属性（`domain / external / reversible / sensitivity`）在定义时声明，由 PolicyEngine 根据这些属性做决策。

**领域路线**（逐步增加，每个领域先到 L2，稳定后再考虑升级）

| 阶段 | 领域                                                         |
| ---- | ------------------------------------------------------------ |
| P1   | 日程提醒、记账、文档与证件、家庭档案                         |
| P2   | 邮件与账单识别、保险与车辆、家居（Home Assistant）、家庭成员 |
| P3   | 健康档案（体检、用药）、孩子教育、采购与库存、出行           |
| P4   | 税务与年度财务盘点、资产与维修、长辈照护、人情往来           |

---

## 14. 数据层汇总

```text
data/
├─ hearth.db
├─ files/<yyyy>/<mm>/<sha256>.<ext>
└─ playbooks/<domain>/<name>.md
```

| 分组       | 表                                                   | 阶段                                              |
| ---------- | ---------------------------------------------------- | ------------------------------------------------- |
| 身份       | household, member                                    | P1 建表                                           |
| 对话       | conversation(engine_id…), message                    | P1                                                |
| 事务       | matter, matter_link, matter_log, obligation_template | P1（模板在 P2）                                   |
| 例行与信号 | routine, signal                                      | P1 建表（routine 只放晨间简报一条），signal 在 P2 |
| 目标       | goal, goal_plan                                      | P2（P1 只在 matter 中预留 goal_id）               |
| 领域       | reminder, fin_txn, file                              | P1                                                |
| 档案       | entity, relation                                     | P1                                                |
| 记忆       | memory                                               | P0                                                |
| 授权与问责 | grant, pending_action, handoff, action_ledger, audit | P1 建表                                           |
| 凭据       | Vault（独立加密文件，不放在主库）                    | P2                                                |

检索：全部使用 SQLite FTS5。记忆多到全文检索不够用时，再加向量检索。

---

## 15. 客户端与 API

- P0：不写界面，直接在本机 Hermes 中使用，先验证工具和隐私链路。
- P1：Hearth PWA，五个页面：**今天（首页）/ 对话 / 事务 / 记忆 / 设置（引擎切换、授权、暂停）**。确认和交接卡片出现在“今天”页顶部，结构见 20.2。
- P2：原生安卓（通知与短信读取、分享菜单、后台推送、端侧模型、加密离线缓存与待同步队列）。

```text
POST /api/v1/conversations                 { engine? }
POST /api/v1/conversations/:id/messages    SSE → EngineEvent
POST /api/v1/files
GET  /api/v1/inbox                         待确认 + 待交接
POST /api/v1/confirmations/:id             { approve }
POST /api/v1/handoffs/:id/complete         { evidenceFileId? }
GET  /api/v1/matters · GET /api/v1/ledger · POST /api/v1/ledger/:id/undo
PUT  /api/v1/settings                      默认引擎、暂停开关、仅本地
GET  /api/v1/engines
GET  /api/v1/models                        各模型来源的健康状态、信任区、队列长度
GET  /api/v1/sync?since=…                  （P2）手机离线缓存增量
POST /api/v1/sync/queue                    （P2）手机离线期间的待同步操作
```

访问方式：Tailscale 私网 + Caddy（TLS + 登录鉴权），不开放公网端口。这些接口可以读写全家的数据，**不能在没有鉴权的情况下暴露**。

---

## 16. 技术栈与仓库结构

### 16.1 选型原则

1. **每一层都用该领域的业界标准语言**，不引入小众语言，也不为了统一硬用一种语言。
2. **语言数量尽量少**：主力两种（TypeScript + Kotlin），Python 作为可选补充。
3. **跨语言靠契约，不靠共享代码**：服务端对外接口用 OpenAPI 描述，工具用 MCP，模型用 OpenAI 兼容协议。各端的客户端代码由契约生成。
4. 版本锁定到 LTS 或稳定版，依赖使用精确版本并提交锁文件。

### 16.2 语言与框架

| 层                                                                 | 语言                           | 主要框架/库                                                                                                          | 为什么是它                                                                                |
| ------------------------------------------------------------------ | ------------------------------ | -------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------- |
| 服务端（Gateway、MCP Server、Model Gateway、Policy、Orchestrator） | **TypeScript**（Node.js LTS）  | Fastify（HTTP/SSE）、官方 MCP TypeScript SDK、Zod（校验）、Drizzle ORM + better-sqlite3、Pino（日志）、OpenTelemetry | MCP 官方 SDK 的一等语言；与 dsh 同栈；前后端可共享类型；I/O 密集型网关的主流选择          |
| Web / PWA                                                          | **TypeScript**                 | React + Vite、TanStack Query、Tailwind CSS、Workbox（PWA 离线）                                                      | 目前最主流的 Web 前端组合，招人和查资料都最方便                                           |
| 安卓 App                                                           | **Kotlin**                     | Jetpack Compose、Material 3、Hilt、Room + SQLCipher、WorkManager、Retrofit/OkHttp、Kotlin Coroutines/Flow            | Google 官方推荐的安卓开发语言和 UI 框架                                                   |
| 端侧推理（安卓）                                                   | **Kotlin** 调用 **C++** 推理库 | MNN-LLM / llama.cpp / LiteRT-LM（通过官方 Android SDK 或 JNI）                                                       | 推理库本身是 C++，Hearth 只写 Kotlin 封装，不自己写 C++                                   |
| AI 处理服务（可选）                                                | **Python** 3.12+               | FastAPI、PaddleOCR、faster-whisper / SenseVoice                                                                      | OCR、语音识别的主流开源实现都是 Python。作为独立服务，通过 HTTP 调用                      |
| 引擎适配                                                           | TypeScript                     | ——                                                                                                                   | Hermes（Python）和 dsh（Node）都作为独立进程，通过 HTTP/JSON-RPC 对接，不需要写它们的语言 |
| 数据库                                                             | SQL（SQLite）                  | FTS5；预留 PostgreSQL 迁移                                                                                           | 零运维、单文件备份                                                                        |
| 部署                                                               | YAML / Shell                   | Docker Compose、systemd、Caddy                                                                                       | 家庭部署的通用做法                                                                        |

不采用的：

- **不用 Go / Rust 写服务端**：它们本身都很好，但 MCP 和前端生态以 TypeScript 为主，多一种语言就多一套工具链和维护成本。如果将来某个组件（例如模型网关）遇到性能瓶颈，可以单独用 Go 重写，接口不变。
- **不用 Flutter / React Native 做安卓**：需要深度调用系统能力（Health Connect、通知读取、端侧推理、Keystore），原生 Kotlin 最直接。
- **服务端不用 Python**：Python 只用在确实需要它生态的 AI 处理上，业务逻辑统一放在 TypeScript。

### 16.3 跨语言契约

```text
contracts/
├─ openapi/hearth-v1.yaml    # /api/v1 的唯一权威定义
│    ├─ 生成 → TypeScript 类型与客户端（Web）
│    ├─ 生成 → Kotlin 客户端（安卓，openapi-generator）
│    └─ 服务端用 Zod schema 实现，并由 CI 校验与 OpenAPI 一致
├─ events/engine-event.schema.json   # EngineEvent（SSE 事件）的 JSON Schema
└─ privacy/rules.json               # 敏感检测规则，主机与手机两端各自实现、共用同一份规则
```

MCP 工具的输入输出 schema 由 Zod 定义，并通过 MCP 协议自动暴露给引擎。

### 16.4 工程规范

| 项             | TypeScript                                                             | Kotlin                                | Python         |
| -------------- | ---------------------------------------------------------------------- | ------------------------------------- | -------------- |
| 包管理         | pnpm workspace                                                         | Gradle（Kotlin DSL）+ Version Catalog | uv             |
| 代码格式与检查 | ESLint + Prettier，`strict` 模式                                       | ktlint + detekt                       | Ruff           |
| 类型           | `tsc --noEmit`，禁止隐式 any                                           | Kotlin 编译器                         | mypy（strict） |
| 测试           | Vitest；Playwright（Web E2E）                                          | JUnit 5 + Compose UI Test             | pytest         |
| CI             | 本地优先：Git 提交钩子 + 自托管 CI（例如 Forgejo/Gitea Actions，可选） | 同左                                  | 同左           |

- 代码与配置都放在 Git 中，每个版本打标签。
- 秘钥不进仓库：统一放在 Vault，配置文件里只写引用名（例如 `vault:deepseek`）。
- 依赖升级走专门的提交，先跑冒烟用例再合并。

### 16.5 仓库结构

```text
hearth/
├─ contracts/            # OpenAPI、事件 schema、隐私规则（跨语言契约）
├─ packages/             # TypeScript（pnpm workspace）
│  ├─ engine/            # AgentEngine 接口、Registry、一致性测试
│  ├─ engine-hermes/
│  ├─ engine-dsh/
│  ├─ mcp-server/        # 家庭工具
│  ├─ policy/            # PolicyEngine（硬规则 + 授权规则 + 默认规则）
│  ├─ orchestrator/      # 事务状态机、调度、升级链、后台任务派发
│  ├─ model-gateway/
│  ├─ connectors/        # 接口（P1）+ 实现（P2 起）
│  ├─ gateway/           # /api/v1、确认、交接、账本、汇报
│  ├─ store/             # 迁移与 Repository
│  └─ web/               # PWA
├─ apps/android/         # Kotlin（P2）原生 App，含 OnDeviceLlm 端侧推理
├─ services/ai-worker/   # Python（可选）OCR、语音识别
├─ config/{hearth.yaml, models.yaml, engines/hermes, engines/dsh}
├─ playbooks/
├─ evals/smoke.yaml      # 每个引擎都要跑；包含隐私泄露用例和越权用例
├─ deploy/               # compose、systemd、看门狗、备份
└─ docs/
```

---

## 17. 路线图

| 阶段              | 周期   | 内容                                                                                                                                                                                                                                                                            | 退出标准                                                                 |
| ----------------- | ------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------ |
| **P0 链路**       | 1~2 周 | Model Gateway（模型注册表：主机 Ollama + 家中其他电脑 + DeepSeek API；信任区路由）；MCP Server（记忆、提醒）；接入本机 Hermes                                                                                                                                                   | 能在 Hermes 里建提醒、存记忆；个人信息全部走本地；直连云端的配置会被拦截 |
| **P1 助理（L1）** | 3~6 周 | Gateway + HermesAdapter；事务、记账、文档、档案；PolicyEngine（默认规则）；确认与交接；行动账本；晨间简报 + 晚间汇报；暂停开关；PWA（今天页 + 记忆页）；引擎进程网络隔离 + 本机接口鉴权；推理优先级调度 + 模型来源健康检查与回退；调度 + ntfy；看门狗、备份、恢复包；DshAdapter | 连续两周每天使用；冒烟用例在两个引擎上都通过                             |
| **P2 参谋（L2）** | 2~3 月 | 义务模板 + 后台任务 + 升级链；目标（Goal）层；用户自定义例行任务；情境信号（手机端）；连接器统一经出网哨兵；Playbook；邮件、日历、HA 连接器；Vault；家庭成员与第二管理员；原生安卓（含端侧模型、离线缓存与同步）                                                                | 至少 3 个领域能主动提议；家人开始使用                                    |
| **P3 代办（L3）** | 按需   | 授权规则；信任统计与升级建议；小额白名单代付；浏览器自动化（沙箱，全程确认）                                                                                                                                                                                                    | 至少 1 个领域稳定运行在 L3，撤销率低于你设定的阈值                       |
| **P4 管家（L4）** | 长期   | 按领域托管；只上报例外；紧急访问                                                                                                                                                                                                                                                | —                                                                        |

**升级触发条件**（出现了再做）：

- 全文检索找不到语义相近的内容 → 加向量检索
- 单一引擎处理的领域太多、工具选错 → 按领域拆分专家引擎（`engine.byDomain` 配置）
- 本地模型处理个人事务的质量不够 → 做脱敏出网
- 某领域撤销率持续为零 → 考虑提升该领域的授权级别

---

## 18. 风险

| 风险                                       | 应对                                                                                               |
| ------------------------------------------ | -------------------------------------------------------------------------------------------------- |
| 智能体误操作造成真实损失                   | 硬规则 + 授权额度 + 行动账本撤销 + 暂停开关；不可逆操作走确认或交接                                |
| 提示词注入（恶意邮件、网页诱导智能体行动） | 外部内容一律标记为 `untrusted_content`，由它触发的对外操作至少需要确认；工具参数中的身份信息不采信 |
| 漏办重要事项                               | 确定性调度 + 升级链 + 看门狗 + 每日汇报                                                            |
| Hermes 或 dsh 接口变化                     | 只通过 MCP、OpenAI 兼容接口和适配器对接；锁定版本；冒烟用例                                        |
| 引擎绕过模型网关                           | `verifyProvisioning` + 引擎进程网络隔离（P1 默认开启，见 21.2）                                    |
| 本机其他程序劫持智能体                     | 所有本机接口强制鉴权，不以“只监听本机”作为安全边界（见 21.3）                                      |
| 家里的模型电脑关机或显卡被占满             | 健康检查 + 自动回退到主机小模型 + 可选网络唤醒；private 请求永不降级到云端                         |
| 手机离线期间的操作绕过授权                 | 端侧只读缓存、只写待同步队列，所有写操作回到主机经 PolicyEngine 执行                               |
| 手机丢失                                   | 离线缓存加密（Android Keystore）+ 生物识别解锁；主机端可吊销该设备                                 |
| 确认太多导致习惯性点“同意”                 | 批量确认 + 基于确认记录建议授权规则（见 21.5）                                                     |
| 自学技能固化了错误做法                     | Hermes 技能只作为 Playbook 草稿，需要你审核后才生效                                                |
| 家庭成员隐私冲突                           | 成员级可见性；智能体只代表单个成员行动                                                             |
| 维护者单点故障                             | 第二管理员、恢复包、文档化                                                                         |

---

## 19. 待确认

1. 本机 Hermes 的版本，以及用 CLI 还是桌面端（P0 需要实测 API Server 和配置项）。
2. 是否同意“付款、转账、签约、实名核验永远由人完成，智能体负责准备和交接”。
3. 家里谁会是第二管理员，是否愿意准备紧急恢复包。
4. P2 最想先接入哪些渠道：邮件、短信、Home Assistant，还是其他。
5. 主机硬件情况，以及是否有第二台常开设备可以运行看门狗。
6. 跑大模型的电脑是否就是 Hearth 主机；如果不是，它的显卡型号和显存多大，是否常开。
7. 是否有自己的云端 GPU 服务器，以及是否愿意把它视为“家庭”信任区。
8. 主力手机型号与内存（决定端侧模型大小）。

---

## 20. 产品参考：Today

### 20.1 Today 是什么

Today 是一款个人 AI 助理 App（Today AI，前豆包 PC 端负责人齐俊元创办），先在海外测试，近期在国内开放下载。依据其官网与 App Store 介绍，核心能力包括：

- **记忆**：记住日常、身边的人、偏好和长期目标，并且由用户掌控这些上下文。
- **主动帮助**：结合作息和日程主动提议，例如发现“昨晚睡眠不足、上午有会”，提议调整当天安排并提前准备材料。
- **任务**：长任务在后台持续执行，也支持定时的例行任务（例如“每 2 小时整理邮件”“工作日 9:00 汇总资料”）。
- **每日简报**、**跨渠道**（App 内和消息渠道，需要处理时发通知）、**连接服务**（邮件、日历、文档等）。
- 页面结构：聊天 / 今天 / 记忆 / 任务 / Spark。

有媒体报道提到它通过云端执行网页和 App 操作，也有人反映记忆准确性和隐私方面的问题。其 App Store 隐私标签显示会收集健康、联系方式、位置等数据。

### 20.2 借鉴与不借鉴

| Today 的做法                                   | Hearth 的取舍                                                                                                              |
| ---------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------- |
| “今天”页作为首页                               | **借鉴**。PWA 和后期原生 App 都以“今天”页为首页（见下方结构），对话降为第二入口                                            |
| 每日简报                                       | **借鉴，并拆成两次**：晨间简报（今天要做什么）+ 晚间汇报（我今天做了什么、出网记录）                                       |
| 用户可自定义例行任务                           | **借鉴**，新增 `routine`（见 20.3）                                                                                        |
| 记忆页，用户掌控上下文                         | **借鉴并加强**：记忆可查看、可修改、可删除；每条记忆显示来源；自动抽取的记忆先进入“待确认”，针对的正是它被反映的准确性问题 |
| 基于作息等情境信号主动提议                     | **借鉴**，新增 `signal`（见 20.4），信号只在本地处理                                                                       |
| 云端执行网页和 App 操作                        | **不借鉴**。与“数据全部本地”冲突。对外操作仍走 Connector + 授权模块 + 交接                                                 |
| 跨消息渠道使用                                 | **推迟**。国内主流 IM 缺少开放的个人机器人接口，而且消息内容会经过第三方；第一阶段只用 ntfy 推送，P3 再评估                |
| 按人群包装使用场景（父母、跑者、自由职业者等） | **借鉴为领域包的呈现方式**：每个领域在“今天”页有自己的卡片                                                                 |

“今天”页结构：

```text
┌ 今天 · 9月28日 周一 ───────────────────────┐
│ ① 需要你处理（确认卡片 / 交接卡片）        │  ← 最高优先级，置顶
│ ② 今日安排（日程 + 今天到期的事务）          │
│ ③ 我在跟进（进行中的后台任务和事务进展）       │
│ ④ 提议（L2 参谋建议，可一键采纳/忽略）        │
│ ⑤ 简报摘要（晨间简报；晚上替换为晚间汇报）     │
└──────────────── [ 对话输入框 / 语音 ] ───────┘
```

对应接口：`GET /api/v1/today` 返回上面五个区块，由 Hearth 按确定性规则聚合。只有“提议”和“简报”两个区块会调用大模型，所以大模型不可用时这个页面也能打开。

### 20.3 例行任务（Routine）

与 `obligation_template` 的区别：义务模板生成“要办的事”（续保、年检），例行任务是“定期让智能体做的工作”（整理、汇总、检查）。

```sql
routine(id, household_id, member_id, title, rrule,
        prompt,                -- 例：“汇总本周支出，与预算对比”
        engine_id,             -- 可空，空时使用 engine.background
        model_hint,            -- 默认 hearth-local
        output,                -- today_card | notify | matter
        active, last_run_at, created_at)
```

- 由 Hearth 调度器触发，调用 `AgentEngine.runTask(origin='schedule')`。
- 写操作照样经过授权模块。无人值守时，除了记录类操作，其余默认都需要确认。
- P1 只内置一条：晨间简报。P2 开放用户用对话创建（“每周日晚上帮我汇总本周支出”）。
- 成本控制：先用确定性检查判断是否有新数据，有才调用模型。参考社区经验，不要每次都唤醒大模型。

### 20.4 情境信号（Signal）

主动帮助的前提是知道“现在的情况”。

```sql
signal(id, household_id, member_id, kind, value_json, source, observed_at, expires_at)
-- kind 例：sleep（来自 Health Connect）、location_zone（到家/离家）、
--      calendar_load（今天会议多少）、weather、device_state（Home Assistant）
```

- 来源：安卓 App（Health Connect、定位围栏，都需要显式授权）、Home Assistant、天气。P2 起接入。
- **只在本地使用**：信号默认 `private`，不出网；位置只存区域标签（home / work / other），不存坐标。
- 使用方式：晨间简报和提议生成时，把近期信号作为上下文注入。另外有少量确定性规则，例如“离家且有未关的设备 → 提醒”。
- 每类信号在设置页可以单独开关、查看和清空。

### 20.5 记忆页

对应 Today 的“记忆”，结合 Hearth 的数据归属：

| 分区         | 内容                                    | 来源                  |
| ------------ | --------------------------------------- | --------------------- |
| 关于我/我们  | 偏好、习惯、目标                        | `memory` 表           |
| 家里的人和物 | 成员、亲友、车、房、户号、保单          | `entity` / `relation` |
| 办事方法     | Playbook                                | `playbooks/`          |
| 待确认       | 自动抽取的候选记忆、Hermes 技能导出草稿 | 确认后转入上面三类    |

每条记忆都显示“从哪次对话/哪份文档得来”，都可以修改或删除。删除是真删除，同时清理派生内容。

---

## 21. 产品参考：Meta Muse

### 21.1 Muse 是什么

Meta 在 2026-09-08 发布的个人 AI 智能体，目前只面向美国和加拿大，支持 iOS、Android、网页和 WhatsApp。上线十天就登顶美国 App Store 免费榜。依据官方公告和媒体报道，要点如下：

- **做事而不是聊天**：发邮件、订餐厅和行程、填表、砍账单、比价下单（用 Stripe Link 生成一次性卡号付款）。
- **目标驱动**：用户说出一个长期目标，它会制定计划、协调时间和资源，然后自己推进；关掉 App 后继续在后台工作，有变化或需要批准时再回来找用户。
- **架构**：每个用户一台云端专属虚拟机（Muse Secure VM），数据和凭据都在里面。同一台机器上有一个与 Muse 在系统层隔离的 **Sentinel（哨兵）智能体**：Muse 的任何动作要出网，都必须经过它批准，必要时由它向用户请求许可。
- **凭据不可见**：密码和支付方式放在安全存储里，Muse 能用但看不到。
- **权限**：可以按“只读 / 可写、单笔交易、单个服务、固定时间窗口”细分授权；发送邮件、付款等敏感操作前询问用户；能看到它做过的和**计划要做的**完整记录；可以要求它“忘掉”某件事。
- Meta 高管也公开承认了确认机制的弱点：每个小步骤都要确认，用户就会习惯性点“同意”。

暴露出的问题（媒体报道）：

- **本机零日漏洞**：有研究人员披露，本地运行的程序和终端命令可以完全控制这个智能体（Ars Technica 等报道）。
- **被 Amazon 封禁**：Amazon 认为它浏览时不表明身份、会保存用户凭据、可以访问账户页和订单历史，存在隐私和安全风险。上线 12 天后，Amazon 屏蔽了它的访问。
- 用户数据全部托管在 Meta 的云上。计划中的“只有用户持有密钥”的加密虚拟机尚未上线。

### 21.2 借鉴一：出网哨兵（最重要）

Muse 的哨兵思路是“智能体本身不能直接上网，所有出站动作都要经过一个它控制不了的守门人”，与 Hearth 的方向一致，而且更彻底。v4 只管住了“模型调用”这一个出口，引擎自己的联网工具、MCP 之外的连接都没有管住。v4.2 补齐：

```text
            ┌─────────── 网络隔离区（引擎进程无外网） ───────────┐
            │  Hermes / dsh 进程                                  │
            │     └─ 只能访问：Model Gateway、Hearth MCP Server    │
            └─────────────────────────────────────────────────────┘
                              │
                              ▼
   Hearth（出网哨兵 = Model Gateway + PolicyEngine + Connectors）
      ├ 模型出网：隐私守卫 + 路由（已有）
      ├ 动作出网：只能通过 Connector，每次都要经过 PolicyEngine（已有）
      └ 其他出站：一律拒绝，并记入审计
```

实现方式（按部署方式选一种）：

- Docker：引擎容器放在 `internal: true` 网络中，只与 Hearth 服务互通。
- 裸机：单独的系统用户运行引擎，用 nftables 按用户（uid）只放行到 Hearth 端口的流量。
- `verifyProvisioning()` 增加一项检查：在引擎环境内尝试访问外网，必须失败。

与 Muse 的区别：Muse 的哨兵是另一个智能体（大模型），Hearth 的哨兵是**确定性代码**（规则 + 策略），不会被提示词说服。需要语义判断的地方（例如“这封邮件的内容是否与任务一致”），P3 可以加一个本地审查模型作为辅助，但最终放行仍由规则决定。

### 21.3 借鉴二（教训）：本机不是安全边界

Muse 的零日漏洞恰好说明：“只监听本机”不等于安全，本机上的任意程序都能访问这些端口。Hearth 所有进程都在同一台主机上，必须同样对待：

- 引擎 API（例如 Hermes 的 8642 端口）、Hearth MCP Server、Model Gateway：**全部强制鉴权**。Hearth 为每个组件签发独立 token，引擎只拿到调用 MCP 和模型网关所需的最小 token。
- 优先使用 Unix Domain Socket，并设置文件权限（0600，属于专用系统用户），其次才是 `127.0.0.1` + token。
- 主机上不装无关软件，不跑来路不明的脚本。浏览器自动化（P3）放在单独的容器里运行。
- `evals/smoke.yaml` 增加一组越权用例：不带 token 或带错 token 访问各本机接口，必须全部失败。

### 21.4 借鉴三：目标（Goal）层

Muse 的“说出目标 → 制定计划 → 自主推进 → 需要时回来找你”，正好补上 Hearth 在事务之上的一层：

```text
Goal（目标）   “今年存 10 万”“孩子期末数学提到 90”“明年春节全家去云南”
  └ Plan       智能体起草，经你确认的步骤与里程碑
      └ Matter 具体事务（已有）
          └ Action 具体操作（已有，经过 PolicyEngine）
```

```sql
goal(id, household_id, member_id, title, why, target_json, due_at,
     status,            -- active | paused | achieved | dropped
     review_rrule,      -- 复盘频率，例如每周
     created_at)
goal_plan(id, goal_id, version, steps_json, approved_by, approved_at)
-- matter 表增加可空字段 goal_id
```

- 计划只有经你确认后才会生成事务；调整计划会生成新版本，旧版本保留。
- 复盘由例行任务（`routine`）驱动：按 `review_rrule` 检查进度，偏离时在“今天”页提出调整建议。
- 放在 P2。P1 只需在 `matter` 表预留可空的 `goal_id` 字段。

### 21.5 借鉴四：确认疲劳

Muse 团队自己承认，确认太多会让用户习惯性点“同意”，这会让整个授权体系失效。Hearth 的做法：

- **分级呈现**：可撤销的本地操作不弹确认，只写进晚间汇报；对外或不可逆的操作才弹确认。
- **批量确认**：同一事务下的多个步骤合成一张卡片，例如“续保：确认方案 + 发邮件给代理人”。
- **从确认中学习授权**：同类操作你连续原样确认 N 次，系统建议把它改为授权规则（Grant）。是否采纳由你决定，并且可以设额度和有效期。
- **细粒度授权**：参考 Muse，授权规则支持“只读 / 可写”“单次”“单个服务”“时间窗口”几个维度。对应 `grant` 表的 `actions_json`、`expires_at` 字段，另增加 `max_uses` 字段（例如“仅限本次”）。
- **统计确认耗时**：确认时间持续变短（例如不到 1 秒）说明你可能没在看，这时降低提醒频率或合并卡片。

### 21.6 借鉴五：“计划中”预告

Muse 不仅展示做过的事，还展示**打算做的事**。Hearth 在“今天”页的“我在跟进”区块中增加“接下来 24 小时我计划做”：列出已排程的例行任务、事务的下一步，以及会自动执行的操作。每一项都可以单独取消或推迟。数据直接来自 `routine.next_run`、`matter.next_action_at` 和已授权的待执行操作，不需要新表。

### 21.7 不借鉴

| Muse 的做法                        | 原因                                                                                                                                                 |
| ---------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------- |
| 云端虚拟机托管全部数据             | 与“数据全部本地”冲突。Hearth 的“虚拟机”就是你家里的主机                                                                                              |
| 代替用户在第三方网站购物、登录账户 | Amazon 封禁事件说明：用智能体替人登录第三方网站，会遇到平台条款、风控和封号风险。国内平台的风控通常更严。继续坚持“有官方 API 才用连接器，否则走交接” |
| 浏览时不表明身份                   | P3 如果做浏览器自动化，只用于你自己的账户，只在你确认后进行，不做规避检测                                                                            |
| 集成支付，由智能体下单             | P3 之前不做。之后也只在授权额度和白名单内进行，最好使用支付平台提供的限额或一次性支付方式                                                            |
| 智能体头像、定制声音               | 不影响核心能力，放入远期                                                                                                                             |

---

## 参考

- [MNN-LLM 安卓应用（阿里巴巴）](https://github.com/alibaba/MNN/blob/master/apps/Android/MnnLlmChat/README.md)
- [LiteRT-LM（Google）](https://developers.googleblog.com/blazing-fast-on-device-genai-with-litert-lm/)
- [Meta：Introducing Muse](https://about.fb.com/news/2026/09/introducing-muse-personal-ai-agent/)
- [TechCrunch：Meta debuts its Muse AI agent](https://techcrunch.com/2026/09/08/meta-debuts-its-muse-ai-agent-will-consumers-trust-it/)
- [Forbes：Muse 发布与安全问题](https://www.forbes.com/sites/gabrielalinzainescu/2026/09/09/meta-launches-muse-personal-ai-agent-as-staff-flag-security-flaws/)
- [Ars Technica：Muse 零日漏洞](https://arstechnica.com/security/2026/09/muse-metas-extraordinarily-privileged-ai-assistant-has-a-serious-0-day/)
- [Amazon 屏蔽 Muse（implicator.ai）](https://www.implicator.ai/amazon-blocks-meta-muse-shopping-agent/)
- [Today 官网](https://today.ai/)
- [Today：App Store 页面](https://apps.apple.com/us/app/today-personal-ai-assistant/id6760608312)
- [Today 国内上线报道（KuCoin 快讯）](https://www.kucoin.com/news/flash/former-doubao-pc-head-qi-junyuan-launches-ai-assistant-today-in-china)
- [Hermes Agent：MCP](https://hermes-agent.nousresearch.com/docs/user-guide/features/mcp)
- [Hermes Agent：本地模型](https://hermes-agent.nousresearch.com/docs/user-guide/local-models)
- [Hermes Agent：程序化集成](https://github.com/nousresearch/hermes-agent/blob/main/website/docs/developer-guide/programmatic-integration.md)
- [Hermes Agent API Server 介绍（fast.io）](https://fast.io/resources/hermes-agent-api-server-guide/)
- [DeepSeek Harness：架构文档](https://github.com/deepseek-ai/deepseek-harness/blob/master/docs/architecture.md)
- [DeepSeek Harness：dsh-mcp-client](https://github.com/deepseek-ai/deepseek-harness/blob/master/packages/mcp/mcp-client/README.md)
- [OpenClaw vs Hermes 对比](https://github.com/RyanAlberts/best-of-Agent-Harnesses/blob/main/comparisons/openclaw-vs-hermes.md)

> 注：框架相关描述依据 2026-09 查阅的文档整理（已改写表述），具体接口以实际安装的版本为准。
