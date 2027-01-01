import type { Migration } from '../migrations.js';

/**
 * E3：统一入口 life_event（EVOLUTION_DESIGN §2.1）。
 * 信号、观察、图片、主人口述都先落这里：按 (source, source_id) 去重，按 fingerprint 跨来源合并。
 */
export const v24LifeEvent: Migration = {
  version: 24,
  name: 'life_event',
  sql: `
CREATE TABLE life_event (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  source        TEXT NOT NULL,
  source_id     TEXT NOT NULL,
  fingerprint   TEXT NOT NULL,
  tier          TEXT NOT NULL DEFAULT 'P2' CHECK (tier IN ('P1','P2')),
  title         TEXT,
  body          TEXT NOT NULL DEFAULT '',
  fields_json   TEXT NOT NULL DEFAULT '{}',
  extractor     TEXT NOT NULL DEFAULT 'rule' CHECK (extractor IN ('rule','llm','vision','owner')),
  status        TEXT NOT NULL DEFAULT 'new' CHECK (status IN ('new','extracted','merged','ignored','failed')),
  merged_into   TEXT,
  occurred_at   TEXT NOT NULL,
  created_at    TEXT NOT NULL,
  expires_at    TEXT NOT NULL,
  UNIQUE (household_id, member_id, source, source_id)
);
CREATE INDEX life_event_fp ON life_event(household_id, member_id, fingerprint, created_at);
CREATE INDEX life_event_status ON life_event(household_id, member_id, status, created_at);
`,
};
