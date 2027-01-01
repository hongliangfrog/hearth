import type { Migration } from '../migrations.js';

/**
 * R06 M3：卡片存储（SPEC §10.4）。
 *   card —— 引擎经 card_present 递交的呈现卡，payload_json 存净化后的引擎字段，
 *          身份/版本/状态/时间由服务端补；surface 决定出现在 Today、聊天还是通知。
 *   card_mute —— 主人「先不看了」的静默表，按 (household, member, topic) 唯一，
 *          mode 决定永久 / 24 小时 / 内容不变三种过期方式。
 */
export const v22Cards: Migration = {
  version: 22,
  name: 'cards',
  sql: `
CREATE TABLE card (
  id              TEXT PRIMARY KEY,
  household_id    TEXT NOT NULL REFERENCES household(id),
  member_id       TEXT NOT NULL REFERENCES member(id),
  topic           TEXT NOT NULL,
  surface         TEXT NOT NULL CHECK (surface IN ('today','chat','notify')),
  payload_json    TEXT NOT NULL,
  priority        REAL NOT NULL DEFAULT 0.5,
  status          TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','done','dismissed','expired')),
  result          TEXT,
  source_engine   TEXT,
  conversation_id TEXT,
  created_at      TEXT NOT NULL,
  updated_at      TEXT NOT NULL,
  expires_at      TEXT
);
CREATE INDEX card_list  ON card(household_id, member_id, surface, status, priority DESC);
CREATE INDEX card_topic ON card(household_id, member_id, topic, created_at);

CREATE TABLE card_mute (
  household_id TEXT NOT NULL,
  member_id    TEXT NOT NULL,
  topic        TEXT NOT NULL,
  mode         TEXT NOT NULL CHECK (mode IN ('topic','24h','until_change')),
  until_at     TEXT,
  fingerprint  TEXT,
  created_at   TEXT NOT NULL,
  PRIMARY KEY (household_id, member_id, topic)
);
`,
};
