/**
 * 数据库迁移。规则：
 * - 只追加，不修改已发布的迁移；
 * - 每个迁移在一个事务中执行；
 * - 所有时间字段为 UTC ISO 8601 文本；所有业务表带 household_id 与 owner_member_id（多成员预留）。
 */
export interface Migration {
  version: number;
  name: string;
  sql: string;
}

export const MIGRATIONS: readonly Migration[] = [
  {
    version: 1,
    name: 'init',
    sql: `
CREATE TABLE household (
  id          TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  timezone    TEXT NOT NULL,
  created_at  TEXT NOT NULL
);

CREATE TABLE member (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  name          TEXT NOT NULL,
  role          TEXT NOT NULL CHECK (role IN ('admin','adult','teen','child','elder')),
  created_at    TEXT NOT NULL
);

-- 访问令牌：只存 SHA-256 摘要，明文只在签发时显示一次
CREATE TABLE access_token (
  id            TEXT PRIMARY KEY,
  token_hash    TEXT NOT NULL UNIQUE,
  kind          TEXT NOT NULL CHECK (kind IN ('device','engine')),
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  engine_id     TEXT,
  label         TEXT NOT NULL,
  scopes        TEXT NOT NULL,           -- JSON 数组：api / mcp / llm
  created_at    TEXT NOT NULL,
  last_used_at  TEXT,
  revoked_at    TEXT
);

CREATE TABLE memory (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  visibility       TEXT NOT NULL DEFAULT 'private' CHECK (visibility IN ('private','household')),
  content          TEXT NOT NULL,
  tags             TEXT NOT NULL DEFAULT '',
  source           TEXT NOT NULL DEFAULT 'conversation',
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL
);
CREATE INDEX memory_owner ON memory(household_id, owner_member_id);

-- trigram 分词：支持中文子串检索（≥3 字符）。更短的查询由 Repository 回退为 LIKE。
CREATE VIRTUAL TABLE memory_fts USING fts5(
  content, tags, content='memory', content_rowid='rowid', tokenize='trigram'
);
CREATE TRIGGER memory_ai AFTER INSERT ON memory BEGIN
  INSERT INTO memory_fts(rowid, content, tags) VALUES (new.rowid, new.content, new.tags);
END;
CREATE TRIGGER memory_ad AFTER DELETE ON memory BEGIN
  INSERT INTO memory_fts(memory_fts, rowid, content, tags) VALUES ('delete', old.rowid, old.content, old.tags);
END;
CREATE TRIGGER memory_au AFTER UPDATE ON memory BEGIN
  INSERT INTO memory_fts(memory_fts, rowid, content, tags) VALUES ('delete', old.rowid, old.content, old.tags);
  INSERT INTO memory_fts(rowid, content, tags) VALUES (new.rowid, new.content, new.tags);
END;

CREATE TABLE reminder (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  title            TEXT NOT NULL,
  note             TEXT,
  due_at           TEXT NOT NULL,
  repeat           TEXT NOT NULL DEFAULT 'none' CHECK (repeat IN ('none','daily','weekly','monthly','yearly')),
  status           TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','done','cancelled')),
  notified_at      TEXT,
  source_ref       TEXT,
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL
);
CREATE INDEX reminder_due ON reminder(status, due_at);

CREATE TABLE conversation (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  engine_id     TEXT NOT NULL,
  title         TEXT,
  created_at    TEXT NOT NULL,
  updated_at    TEXT NOT NULL
);
CREATE INDEX conversation_member ON conversation(member_id, updated_at);

CREATE TABLE message (
  id               TEXT PRIMARY KEY,
  conversation_id  TEXT NOT NULL REFERENCES conversation(id) ON DELETE CASCADE,
  role             TEXT NOT NULL CHECK (role IN ('user','assistant')),
  content          TEXT NOT NULL,
  status           TEXT NOT NULL DEFAULT 'complete' CHECK (status IN ('complete','error','cancelled')),
  created_at       TEXT NOT NULL
);
CREATE INDEX message_conversation ON message(conversation_id, created_at);

-- 待确认操作：需要确认的工具调用先记录在这里，用户批准后才执行
CREATE TABLE pending_action (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  engine_id     TEXT,
  tool          TEXT NOT NULL,
  args_json     TEXT NOT NULL,
  preview       TEXT NOT NULL,
  reason        TEXT NOT NULL,
  status        TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','approved','rejected','expired','failed')),
  result_json   TEXT,
  created_at    TEXT NOT NULL,
  expires_at    TEXT NOT NULL,
  decided_at    TEXT
);
CREATE INDEX pending_action_status ON pending_action(household_id, status);

-- 审计：工具调用、模型请求（含出网）、确认决定。只追加。
CREATE TABLE audit (
  id            TEXT PRIMARY KEY,
  ts            TEXT NOT NULL,
  household_id  TEXT NOT NULL,
  member_id     TEXT,
  actor         TEXT NOT NULL,           -- member:<id> / engine:<id> / system
  action        TEXT NOT NULL,           -- llm.request / tool.<name> / confirmation.<decision> ...
  decision      TEXT,                    -- allow / confirm / deny / ok / error
  target        TEXT,
  sensitivity   TEXT,
  zone          TEXT,
  provider      TEXT,
  model         TEXT,
  tokens_in     INTEGER,
  tokens_out    INTEGER,
  duration_ms   INTEGER,
  detail_json   TEXT
);
CREATE INDEX audit_ts ON audit(household_id, ts);
CREATE INDEX audit_provider_ts ON audit(provider, ts);

CREATE TABLE setting (
  household_id  TEXT NOT NULL REFERENCES household(id),
  key           TEXT NOT NULL,
  value_json    TEXT NOT NULL,
  updated_at    TEXT NOT NULL,
  PRIMARY KEY (household_id, key)
);
`,
  },
  {
    version: 2,
    name: 'butler',
    sql: `
-- 手机上报的原始信号（通知、短信、分享）。原文只保存在家庭信任区，expires_at 后由清理任务删除。
CREATE TABLE signal (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  device_token_id  TEXT NOT NULL,
  source           TEXT NOT NULL CHECK (source IN ('sms','notification','share','manual')),
  source_id        TEXT NOT NULL,
  sender           TEXT,
  title            TEXT,
  text             TEXT NOT NULL,
  kind             TEXT NOT NULL,
  fields_json      TEXT NOT NULL DEFAULT '{}',
  matter_id        TEXT,
  received_at      TEXT NOT NULL,
  created_at       TEXT NOT NULL,
  expires_at       TEXT NOT NULL,
  UNIQUE (device_token_id, source, source_id)
);
CREATE INDEX signal_expires ON signal(expires_at);

-- 事务：一件有状态、有期限的事（快递、账单、行程、预约……）。
-- dedupe_key 用于把同一件事的多条信号合并（例如同一快递的到站与签收）。
CREATE TABLE matter (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  kind             TEXT NOT NULL,
  title            TEXT NOT NULL,
  detail           TEXT,
  status           TEXT NOT NULL DEFAULT 'open' CHECK (status IN ('open','done','dismissed')),
  due_at           TEXT,
  fields_json      TEXT NOT NULL DEFAULT '{}',
  dedupe_key       TEXT,
  source           TEXT NOT NULL DEFAULT 'signal',
  goal_id          TEXT,
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL,
  closed_at        TEXT
);
CREATE INDEX matter_open ON matter(household_id, owner_member_id, status, due_at);
CREATE UNIQUE INDEX matter_dedupe ON matter(household_id, owner_member_id, dedupe_key) WHERE dedupe_key IS NOT NULL;

-- 主动推送候选与投放记录。主动引擎据此执行打扰预算与反馈降档。
CREATE TABLE nudge (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  matter_id        TEXT REFERENCES matter(id) ON DELETE CASCADE,
  category         TEXT NOT NULL,
  tier             TEXT NOT NULL CHECK (tier IN ('now','moment','digest','log')),
  title            TEXT NOT NULL,
  body             TEXT NOT NULL,
  actions_json     TEXT NOT NULL DEFAULT '[]',
  status           TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','delivered','dismissed','acted','expired')),
  not_before       TEXT NOT NULL,
  expires_at       TEXT,
  delivered_at     TEXT,
  attempt          INTEGER NOT NULL DEFAULT 1,
  created_at       TEXT NOT NULL,
  UNIQUE (matter_id, category, attempt)
);
CREATE INDEX nudge_pending ON nudge(household_id, owner_member_id, status, not_before);

-- 反馈：有用 / 没用 / 别再提醒这类。用于按类别调整推送档位。
CREATE TABLE feedback (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  nudge_id         TEXT,
  category         TEXT NOT NULL,
  verdict          TEXT NOT NULL CHECK (verdict IN ('useful','useless','mute')),
  created_at       TEXT NOT NULL
);
CREATE INDEX feedback_category ON feedback(household_id, owner_member_id, category, created_at);

-- 手机当前情境（最近一次上报）：是否在家等。只保存最新状态，不保存轨迹。
CREATE TABLE presence (
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  at_home          INTEGER,
  changed_at       TEXT NOT NULL,
  PRIMARY KEY (household_id, owner_member_id)
);

-- 记账（由动账信号自动生成，也可手动）
CREATE TABLE fin_txn (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  direction        TEXT NOT NULL CHECK (direction IN ('out','in')),
  amount           REAL NOT NULL,
  currency         TEXT NOT NULL DEFAULT 'CNY',
  merchant         TEXT,
  category         TEXT NOT NULL DEFAULT '其他',
  card_tail        TEXT,
  occurred_at      TEXT NOT NULL,
  signal_id        TEXT UNIQUE,
  note             TEXT,
  created_at       TEXT NOT NULL
);
CREATE INDEX fin_txn_time ON fin_txn(household_id, owner_member_id, occurred_at);
`,
  },
  {
    version: 3,
    name: 'goals',
    sql: `
-- 用户在手机上对目标层级的调整（宪章文件本身不被修改）
CREATE TABLE goal_override (
  household_id  TEXT NOT NULL REFERENCES household(id),
  goal_id       TEXT NOT NULL,
  tier          TEXT CHECK (tier IN ('focus','watch','dormant')),
  updated_by    TEXT NOT NULL,
  updated_at    TEXT NOT NULL,
  PRIMARY KEY (household_id, goal_id)
);

-- 能力评测结果：某个模型 / 引擎组合在某项能力上的得分。取最近一次。
CREATE TABLE capability_score (
  capability     TEXT PRIMARY KEY,
  score          REAL NOT NULL,
  evaluated_with TEXT NOT NULL,
  detail_json    TEXT,
  evaluated_at   TEXT NOT NULL
);

-- 事务与目标的关联（一件事可以关联多个目标）
CREATE TABLE matter_goal (
  matter_id  TEXT NOT NULL REFERENCES matter(id) ON DELETE CASCADE,
  goal_id    TEXT NOT NULL,
  PRIMARY KEY (matter_id, goal_id)
);
CREATE INDEX matter_goal_goal ON matter_goal(goal_id);

-- 推送所属的目标（用于按目标统计有用率、汇报）
ALTER TABLE nudge ADD COLUMN goal_id TEXT;
-- 与事务无关的推送（例如某笔异常扣费）用 dedupe_key 去重
ALTER TABLE nudge ADD COLUMN dedupe_key TEXT;
CREATE UNIQUE INDEX nudge_dedupe ON nudge(household_id, owner_member_id, dedupe_key) WHERE dedupe_key IS NOT NULL;

-- 家庭档案（入职时填写，之后持续补充）：键值形式，按类别分组
CREATE TABLE profile_fact (
  household_id  TEXT NOT NULL REFERENCES household(id),
  category      TEXT NOT NULL,
  key           TEXT NOT NULL,
  value         TEXT NOT NULL,
  updated_at    TEXT NOT NULL,
  PRIMARY KEY (household_id, category, key)
);

-- 入职进度
CREATE TABLE onboarding (
  household_id  TEXT PRIMARY KEY REFERENCES household(id),
  step          TEXT NOT NULL,
  completed_at  TEXT,
  updated_at    TEXT NOT NULL
);
`,
  },
  {
    version: 4,
    name: 'butler_log',
    sql: `
-- 管家日志（docs/BUTLER_UPGRADE.md 3.3）：每个自主动作留痕，给人看的一句话 + 关联对象。
-- 与 audit 的区别：audit 面向安全审计（谁调用了什么），butler_log 面向主人（管家帮我做了什么）。
CREATE TABLE butler_log (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  actor            TEXT NOT NULL,
  kind             TEXT NOT NULL,
  summary          TEXT NOT NULL,
  matter_id        TEXT,
  goal_id          TEXT,
  created_at       TEXT NOT NULL
);
CREATE INDEX butler_log_time ON butler_log(household_id, owner_member_id, created_at);
CREATE INDEX butler_log_goal ON butler_log(goal_id, created_at);
`,
  },
  {
    version: 5,
    name: 'butler_task',
    sql: `
-- 管家任务（docs/GAP_ANALYSIS.md 3.1）：交代一件事，智能体在后台处理，完成后推送结果。
-- 每个任务对应一个 Hearth 会话，过程与结果都在会话里可见。
CREATE TABLE butler_task (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  engine_id        TEXT NOT NULL,
  conversation_id  TEXT NOT NULL REFERENCES conversation(id),
  kind             TEXT NOT NULL DEFAULT 'ask',
  title            TEXT NOT NULL,
  prompt           TEXT NOT NULL,
  status           TEXT NOT NULL CHECK (status IN ('queued','running','done','failed','cancelled')),
  result           TEXT,
  error            TEXT,
  tool_calls       INTEGER NOT NULL DEFAULT 0,
  created_at       TEXT NOT NULL,
  started_at       TEXT,
  finished_at      TEXT
);
CREATE INDEX butler_task_owner ON butler_task(household_id, owner_member_id, created_at);
CREATE INDEX butler_task_status ON butler_task(status, created_at);
`,
  },
  {
    version: 6,
    name: 'm1_everyday',
    sql: `
-- 预算（docs/CAPABILITY_GAPS.md 6）：按类别每月预算；category 为 '*' 表示总预算
CREATE TABLE budget (
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  category         TEXT NOT NULL,
  monthly_amount   REAL NOT NULL CHECK (monthly_amount > 0),
  updated_at       TEXT NOT NULL,
  PRIMARY KEY (household_id, owner_member_id, category)
);

-- 管家日志可撤销（docs/CAPABILITY_GAPS.md 10）：记录撤销所需的对象，撤销后标记时间
ALTER TABLE butler_log ADD COLUMN undo_json TEXT;
ALTER TABLE butler_log ADD COLUMN undone_at TEXT;

-- 记账来源：sms / notification / import:alipay / import:wechat / import:bank / manual
ALTER TABLE fin_txn ADD COLUMN source TEXT NOT NULL DEFAULT 'signal';
-- 导入去重：同一来源的同一笔交易（交易单号或 日期+金额+商户 的哈希）
ALTER TABLE fin_txn ADD COLUMN external_id TEXT;
CREATE UNIQUE INDEX fin_txn_external ON fin_txn(household_id, owner_member_id, external_id) WHERE external_id IS NOT NULL;

-- 手机系统日历同步过来的日程（只读镜像；手机是真实来源）
CREATE TABLE calendar_event (
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  event_id         TEXT NOT NULL,
  title            TEXT NOT NULL,
  location         TEXT,
  start_at         TEXT NOT NULL,
  end_at           TEXT NOT NULL,
  all_day          INTEGER NOT NULL DEFAULT 0,
  synced_at        TEXT NOT NULL,
  PRIMARY KEY (household_id, owner_member_id, event_id)
);
CREATE INDEX calendar_event_time ON calendar_event(household_id, owner_member_id, start_at);

-- 家庭成员邀请：管理员生成一次性邀请码，家人在自己的手机上用它配对
CREATE TABLE member_invite (
  code_hash        TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  created_at       TEXT NOT NULL,
  expires_at       TEXT NOT NULL,
  used_at          TEXT
);
`,
  },
  {
    version: 7,
    name: 'memory_embedding',
    sql: `
-- 语义记忆（docs/PRODUCT_BACKLOG.md 3C.1）：每条记忆一个向量（JSON 数组），model 变化时重建
CREATE TABLE memory_embedding (
  memory_id   TEXT PRIMARY KEY REFERENCES memory(id) ON DELETE CASCADE,
  model       TEXT NOT NULL,
  vector_json TEXT NOT NULL,
  created_at  TEXT NOT NULL
);
`,
  },
  {
    version: 8,
    name: 'device_outbox',
    sql: `
-- 手机通知收件箱：管家要推给某个成员的通知，手机后台拉取后在本机弹出（不依赖第三方推送）
CREATE TABLE device_outbox (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  title            TEXT NOT NULL,
  body             TEXT NOT NULL,
  priority         INTEGER NOT NULL DEFAULT 3,
  ref_json         TEXT NOT NULL DEFAULT '{}',
  created_at       TEXT NOT NULL,
  expires_at       TEXT NOT NULL
);
CREATE INDEX device_outbox_member ON device_outbox(household_id, member_id, created_at);
`,
  },
  {
    version: 9,
    name: 'steward',
    sql: `
-- 自主管家（docs/STEWARD.md）

-- 观察流：所有信息来源统一写成“观察”，管家在工作循环里自己看、自己判断
CREATE TABLE observation (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  source           TEXT NOT NULL,
  kind             TEXT NOT NULL,
  title            TEXT,
  body             TEXT NOT NULL,
  meta_json        TEXT NOT NULL DEFAULT '{}',
  dedupe_key       TEXT,
  occurred_at      TEXT NOT NULL,
  created_at       TEXT NOT NULL,
  seen_at          TEXT
);
CREATE INDEX observation_unseen ON observation(household_id, member_id, seen_at, created_at);
CREATE UNIQUE INDEX observation_dedupe ON observation(household_id, member_id, dedupe_key) WHERE dedupe_key IS NOT NULL;

-- 授权：每位成员对每项能力的开关
CREATE TABLE capability_grant (
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  capability       TEXT NOT NULL,
  enabled          INTEGER NOT NULL,
  updated_at       TEXT NOT NULL,
  PRIMARY KEY (household_id, member_id, capability)
);

-- 手机上报的能力清单（每台设备一份，整体替换）
CREATE TABLE device_manifest (
  token_id         TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  manifest_json    TEXT NOT NULL,
  updated_at       TEXT NOT NULL
);

-- 设备指令队列：管家调用手机上的工具，手机领取执行后回传
CREATE TABLE device_command (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  capability       TEXT NOT NULL,
  action           TEXT NOT NULL,
  args_json        TEXT NOT NULL,
  status           TEXT NOT NULL DEFAULT 'queued',
  result_json      TEXT,
  created_at       TEXT NOT NULL,
  claimed_at       TEXT,
  finished_at      TEXT,
  expires_at       TEXT NOT NULL
);
CREATE INDEX device_command_queue ON device_command(household_id, member_id, status, created_at);

-- 管家的工作笔记：它给自己定的做事规矩，下次醒来会看到
CREATE TABLE steward_note (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  content          TEXT NOT NULL,
  origin           TEXT NOT NULL,
  created_at       TEXT NOT NULL
);

-- 管家给自己约的时间：到点醒来再看看
CREATE TABLE steward_wake (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  at               TEXT NOT NULL,
  reason           TEXT NOT NULL,
  done_at          TEXT
);
CREATE INDEX steward_wake_due ON steward_wake(done_at, at);

-- 每次工作循环的记录：为什么醒、看了多少、做了什么、怎么想的
CREATE TABLE steward_run (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  trigger          TEXT NOT NULL,
  observations     INTEGER NOT NULL DEFAULT 0,
  tool_calls       INTEGER NOT NULL DEFAULT 0,
  summary          TEXT,
  status           TEXT NOT NULL,
  started_at       TEXT NOT NULL,
  finished_at      TEXT
);
CREATE INDEX steward_run_member ON steward_run(household_id, member_id, started_at);
`,
  },
  {
    version: 10,
    name: 'plan',
    sql: `
-- 计划（docs/BENCHMARK_MUSE.md M1）：目标 → 里程碑 → 由管家推进
CREATE TABLE plan (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  title            TEXT NOT NULL,
  why              TEXT,
  goal_id          TEXT,
  status           TEXT NOT NULL DEFAULT 'active',
  milestones_json  TEXT NOT NULL DEFAULT '[]',
  progress_json    TEXT NOT NULL DEFAULT '[]',
  next             TEXT,
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL
);
CREATE INDEX plan_owner ON plan(household_id, owner_member_id, status, updated_at);
`,
  },
  {
    version: 11,
    name: 'routines',
    sql: `
-- 定时任务（docs/BENCHMARK.md T1）：主人交代“每周五晚上帮我……”，到点自动生成一个后台任务
CREATE TABLE routine (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  title            TEXT NOT NULL,
  prompt           TEXT NOT NULL,
  repeat           TEXT NOT NULL,
  next_at          TEXT NOT NULL,
  last_run_at      TEXT,
  active           INTEGER NOT NULL DEFAULT 1,
  created_at       TEXT NOT NULL
);
CREATE INDEX routine_due ON routine(active, next_at);
`,
  },
  {
    version: 12,
    name: 'action_feedback',
    sql: `
-- 越用越准（docs/LEAP.md L4.1、L4.2）：对管家每个动作和推送的显式与隐式反馈
-- target_type：journal / nudge / outbox；signal：useful / useless / never（显式），opened / ignored / undone（隐式）
CREATE TABLE action_feedback (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  target_type      TEXT NOT NULL,
  target_id        TEXT NOT NULL,
  kind             TEXT,
  signal           TEXT NOT NULL,
  note             TEXT,
  created_at       TEXT NOT NULL,
  UNIQUE (member_id, target_type, target_id, signal)
);
CREATE INDEX action_feedback_member ON action_feedback(household_id, member_id, created_at);
`,
  },
  {
    version: 13,
    name: 'matter_ledger',
    sql: `
-- 接管（docs/TAKEOVER.md 3.1）：事务成为唯一的“一本账”，每件事有负责人、阶段、下一步与硬截止。
-- status 保持 open/done/dismissed 不变（兼容现有代码），phase 只在 status='open' 时有意义。
ALTER TABLE matter ADD COLUMN assignee     TEXT;
ALTER TABLE matter ADD COLUMN phase        TEXT NOT NULL DEFAULT 'active'
  CHECK (phase IN ('active','decide','waiting','paused'));
ALTER TABLE matter ADD COLUMN next_action  TEXT;
ALTER TABLE matter ADD COLUMN next_at      TEXT;
ALTER TABLE matter ADD COLUMN waiting_on   TEXT;
ALTER TABLE matter ADD COLUMN deadline_at  TEXT;
ALTER TABLE matter ADD COLUMN playbook_id  TEXT;
ALTER TABLE matter ADD COLUMN plan_id      TEXT;
ALTER TABLE matter ADD COLUMN level        TEXT;
CREATE INDEX matter_next ON matter(status, next_at);
CREATE INDEX matter_deadline ON matter(status, deadline_at);

-- 事务的每次推进：谁、做了什么、结果。是“为什么”的来源，也是管家日志按事务的视图。
CREATE TABLE matter_event (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  matter_id        TEXT NOT NULL REFERENCES matter(id) ON DELETE CASCADE,
  actor            TEXT NOT NULL,
  kind             TEXT NOT NULL,
  summary          TEXT NOT NULL,
  data_json        TEXT NOT NULL DEFAULT '{}',
  created_at       TEXT NOT NULL
);
CREATE INDEX matter_event_matter ON matter_event(matter_id, created_at);

-- 截止兜底的投放记录：每件事每个节点（7d/3d/1d/due）只推一次
CREATE TABLE deadline_alert (
  matter_id        TEXT NOT NULL REFERENCES matter(id) ON DELETE CASCADE,
  stage            TEXT NOT NULL,
  sent_at          TEXT NOT NULL,
  PRIMARY KEY (matter_id, stage)
);
`,
  },
  {
    version: 14,
    name: 'device_sync',
    sql: `
-- 手机离线期间的待同步操作（docs/shengji/UPGRADE_REQUIREMENTS.md D-3b/D-6）：
-- 端侧只写队列、不执行写操作；联网后回放，每条在这里走同一套授权管线。
-- client_op_id 由手机生成（UUID），同一操作重放只会执行一次。
CREATE TABLE sync_op (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  owner_member_id  TEXT NOT NULL REFERENCES member(id),
  client_op_id     TEXT NOT NULL,
  kind             TEXT NOT NULL,
  payload_json     TEXT NOT NULL DEFAULT '{}',
  result_json      TEXT,
  created_at       TEXT NOT NULL,
  UNIQUE (household_id, owner_member_id, client_op_id)
);
CREATE INDEX sync_op_member ON sync_op(household_id, owner_member_id, created_at);
`,
  },
  {
    version: 15,
    name: 'agent_mind',
    sql: `
-- 懂我的管家（.kiro/specs/standalone-mobile-runtime 需求 11、24、26–29）

-- 写工具幂等：同一幂等键只执行一次，返回首次结果（保留 7 天）
CREATE TABLE idempotency (
  key              TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  tool             TEXT NOT NULL,
  result_json      TEXT NOT NULL,
  created_at       TEXT NOT NULL
);
CREATE INDEX idempotency_created ON idempotency(created_at);

-- 用户模型：管家对主人的结构化理解，每项带证据与置信度
CREATE TABLE user_trait (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  kind             TEXT NOT NULL CHECK (kind IN ('fact','preference','routine','decision_style','relation','goal')),
  key              TEXT NOT NULL,
  value_json       TEXT NOT NULL,
  confidence       REAL NOT NULL DEFAULT 0.5,
  status           TEXT NOT NULL DEFAULT 'inferred' CHECK (status IN ('confirmed','inferred','rejected')),
  evidence_json    TEXT NOT NULL DEFAULT '[]',
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL,
  UNIQUE (household_id, member_id, kind, key)
);
CREATE INDEX user_trait_member ON user_trait(household_id, member_id, status);

-- 决策说明
CREATE TABLE decision_memo (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  matter_id        TEXT,
  conversation_id  TEXT,
  memo_json        TEXT NOT NULL,
  chosen_option    TEXT,
  chosen_note      TEXT,
  chosen_at        TEXT,
  created_at       TEXT NOT NULL
);
CREATE INDEX decision_memo_member ON decision_memo(household_id, member_id, created_at);

-- 主动发现
CREATE TABLE insight (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  kind             TEXT NOT NULL,
  fingerprint      TEXT NOT NULL,
  title            TEXT NOT NULL,
  body             TEXT NOT NULL DEFAULT '',
  evidence_json    TEXT NOT NULL DEFAULT '[]',
  impact           REAL NOT NULL,
  urgency          REAL NOT NULL,
  confidence       REAL NOT NULL,
  score            REAL NOT NULL,
  actions_json     TEXT NOT NULL DEFAULT '[]',
  source           TEXT NOT NULL DEFAULT 'detector',
  status           TEXT NOT NULL DEFAULT 'open' CHECK (status IN ('open','delivered','acted','dismissed','muted','expired')),
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL
);
CREATE INDEX insight_member ON insight(household_id, member_id, status, score);
CREATE INDEX insight_fp ON insight(household_id, member_id, fingerprint, created_at);

-- 各类 Insight 的反馈权重
CREATE TABLE insight_weight (
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  kind             TEXT NOT NULL,
  weight           REAL NOT NULL DEFAULT 1.0,
  useful           INTEGER NOT NULL DEFAULT 0,
  useless          INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (household_id, member_id, kind)
);

-- 复盘
CREATE TABLE review (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  kind             TEXT NOT NULL CHECK (kind IN ('matter','daily','weekly','monthly')),
  period           TEXT NOT NULL,
  title            TEXT NOT NULL,
  body             TEXT NOT NULL,
  actions_json     TEXT NOT NULL DEFAULT '[]',
  evidence_json    TEXT NOT NULL DEFAULT '[]',
  created_at       TEXT NOT NULL,
  UNIQUE (household_id, member_id, kind, period)
);
CREATE INDEX review_member ON review(household_id, member_id, created_at);

-- 多图多模态
CREATE TABLE media_batch (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  source           TEXT NOT NULL,
  note             TEXT,
  count            INTEGER NOT NULL,
  status           TEXT NOT NULL DEFAULT 'processing' CHECK (status IN ('processing','done','partial','failed')),
  summary          TEXT,
  analysis_json    TEXT,
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL
);
CREATE TABLE media_item (
  id               TEXT PRIMARY KEY,
  batch_id         TEXT NOT NULL REFERENCES media_batch(id) ON DELETE CASCADE,
  household_id     TEXT NOT NULL REFERENCES household(id),
  idx              INTEGER NOT NULL,
  sha256           TEXT NOT NULL,
  mime             TEXT NOT NULL,
  ocr_text         TEXT,
  vision_text      TEXT,
  kind             TEXT,
  extracted_json   TEXT,
  status           TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','done','failed','skipped')),
  error            TEXT,
  created_at       TEXT NOT NULL,
  expires_at       TEXT
);
CREATE INDEX media_item_batch ON media_item(batch_id, idx);

-- 技能状态与凭据（凭据密文由 SettingsRepo 同一把密钥加密）
CREATE TABLE skill_state (
  id               TEXT PRIMARY KEY,
  enabled          INTEGER NOT NULL DEFAULT 1,
  last_test_at     TEXT,
  last_test_ok     INTEGER
);

-- 每轮轨迹（诊断与评测回放）
CREATE TABLE turn_trace (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  conversation_id  TEXT,
  engine           TEXT,
  model            TEXT,
  context_json     TEXT,
  calls_json       TEXT NOT NULL DEFAULT '[]',
  first_token_ms   INTEGER,
  total_ms         INTEGER,
  status           TEXT NOT NULL,
  issues_json      TEXT NOT NULL DEFAULT '[]',
  created_at       TEXT NOT NULL
);
CREATE INDEX turn_trace_member ON turn_trace(household_id, member_id, created_at);

-- 手机敏感能力使用审计
CREATE TABLE device_usage_audit (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  capability       TEXT NOT NULL,
  reason           TEXT,
  actor            TEXT NOT NULL,
  at               TEXT NOT NULL
);
CREATE INDEX device_usage_member ON device_usage_audit(household_id, member_id, at);
`,
  },
];
