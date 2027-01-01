import type { Migration } from '../migrations.js';

/** E6：执行计划与步骤（EVOLUTION_DESIGN §2.6）。 */
export const v29Exec: Migration = {
  version: 29,
  name: 'exec',
  sql: `
CREATE TABLE exec_plan (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  matter_id     TEXT,
  title         TEXT NOT NULL,
  level         TEXT NOT NULL DEFAULT 'L1' CHECK (level IN ('L0','L1','L2','L3')),
  status        TEXT NOT NULL DEFAULT 'planned'
                CHECK (status IN ('planned','awaiting_confirm','running','awaiting_evidence','done','unconfirmed','failed','cancelled')),
  error         TEXT,
  created_at    TEXT NOT NULL,
  updated_at    TEXT NOT NULL
);
CREATE INDEX exec_plan_list ON exec_plan(household_id, member_id, status, updated_at);

CREATE TABLE exec_step (
  id             TEXT PRIMARY KEY,
  plan_id        TEXT NOT NULL REFERENCES exec_plan(id) ON DELETE CASCADE,
  idx            INTEGER NOT NULL,
  title          TEXT NOT NULL,
  action         TEXT NOT NULL,
  args_json      TEXT NOT NULL DEFAULT '{}',
  evidence_kind  TEXT NOT NULL DEFAULT 'owner_confirm',
  evidence_arg   TEXT,
  status         TEXT NOT NULL DEFAULT 'pending'
                 CHECK (status IN ('pending','running','awaiting_evidence','done','unconfirmed','failed')),
  result_text    TEXT,
  evidence_text  TEXT,
  deadline_at    TEXT,
  started_at     TEXT,
  finished_at    TEXT,
  UNIQUE (plan_id, idx)
);
`,
};
