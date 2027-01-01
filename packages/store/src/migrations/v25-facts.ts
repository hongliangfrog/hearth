import type { Migration } from '../migrations.js';

/**
 * E3：事实层（EVOLUTION_DESIGN §2.2）。
 * 六类实体共用一张宽表 fact（kind 区分，专有字段进 attrs_json），比六张表更易合并与查询；
 * 出处在 fact_source。matter 挂实体用 fact_kind / fact_id。
 */
export const v25Facts: Migration = {
  version: 25,
  name: 'facts',
  sql: `
CREATE TABLE fact (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  kind          TEXT NOT NULL CHECK (kind IN ('person','money','commitment','asset_doc','health','place')),
  title         TEXT NOT NULL,
  attrs_json    TEXT NOT NULL DEFAULT '{}',
  confidence    REAL NOT NULL DEFAULT 0.8,
  verified_at   TEXT,
  status        TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','archived')),
  dedupe_key    TEXT NOT NULL,
  due_at        TEXT,
  amount_cents  INTEGER,
  occurred_at   TEXT,
  created_at    TEXT NOT NULL,
  updated_at    TEXT NOT NULL
);
CREATE UNIQUE INDEX fact_dedupe ON fact(household_id, member_id, kind, dedupe_key) WHERE status = 'active';
CREATE INDEX fact_list ON fact(household_id, member_id, kind, status, updated_at);
CREATE INDEX fact_due ON fact(household_id, member_id, due_at) WHERE due_at IS NOT NULL;

CREATE TABLE fact_source (
  id            TEXT PRIMARY KEY,
  fact_id       TEXT NOT NULL REFERENCES fact(id) ON DELETE CASCADE,
  life_event_id TEXT,
  field         TEXT,
  label         TEXT,
  created_at    TEXT NOT NULL
);
CREATE INDEX fact_source_fact ON fact_source(fact_id);

ALTER TABLE matter ADD COLUMN fact_kind TEXT;
ALTER TABLE matter ADD COLUMN fact_id TEXT;
`,
};
