import type { Migration } from '../migrations.js';

/**
 * R06 M7：专家顾问存储（SPEC §13.4）。
 *   advice —— 一个对象（subject）绑定一个会话、可有多个建议版本。status 只在
 *          generating/ready/failed 三态间迁移；conversation_id 与 subject 都是唯一键，
 *          保证「连点不产生第二条 advice」「一个会话只服务一份建议」。
 *   advice_version —— 每版完整内容（payload_json 存补全后的 AdviceVersion）；版本号
 *          由 Hearth 在 addVersion 事务里生成，引擎不填（§14.20）。
 */
export const v23Advice: Migration = {
  version: 23,
  name: 'advice',
  sql: `
CREATE TABLE advice (
  id               TEXT PRIMARY KEY,
  household_id     TEXT NOT NULL REFERENCES household(id),
  member_id        TEXT NOT NULL REFERENCES member(id),
  subject_kind     TEXT NOT NULL,
  subject_id       TEXT NOT NULL,
  subject_title    TEXT NOT NULL,
  fingerprint      TEXT NOT NULL,
  disciplines_json TEXT NOT NULL,
  conversation_id  TEXT NOT NULL,
  status           TEXT NOT NULL CHECK (status IN ('generating','ready','failed')),
  current_version  INTEGER NOT NULL DEFAULT 0,
  task_id          TEXT,
  error            TEXT,
  created_at       TEXT NOT NULL,
  updated_at       TEXT NOT NULL
);
CREATE UNIQUE INDEX advice_subject ON advice(household_id, member_id, subject_kind, subject_id);
CREATE UNIQUE INDEX advice_conversation ON advice(conversation_id);

CREATE TABLE advice_version (
  advice_id     TEXT NOT NULL REFERENCES advice(id),
  version       INTEGER NOT NULL,
  payload_json  TEXT NOT NULL,
  source_engine TEXT,
  created_at    TEXT NOT NULL,
  PRIMARY KEY (advice_id, version)
);
`,
};
