import type { Migration } from '../migrations.js';

/** 需求 2.3：引擎会话映射。重启后用 (会话, 引擎) 找回引擎侧的会话 ID，接上原会话。 */
export const v16EngineSession: Migration = {
  version: 16,
  name: 'engine_session',
  sql: `
CREATE TABLE engine_session (
  conversation_id  TEXT NOT NULL REFERENCES conversation(id) ON DELETE CASCADE,
  engine_id        TEXT NOT NULL,
  engine_session   TEXT NOT NULL,
  updated_at       TEXT NOT NULL,
  PRIMARY KEY (conversation_id, engine_id)
);

-- 引擎熔断记录：连续失败后回退到 butler，写入管家日志（需求 2.2）
CREATE TABLE engine_health (
  engine_id       TEXT PRIMARY KEY,
  failures        INTEGER NOT NULL DEFAULT 0,
  fallback_until  TEXT,
  last_error      TEXT,
  updated_at      TEXT NOT NULL
);
`,
};
