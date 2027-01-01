import type { Migration } from '../migrations.js';

/** 需求 8.3 / 8.5：剧本运行记录与草稿；记忆冲突检测（需求 6.2）。 */
export const v18Playbook: Migration = {
  version: 18,
  name: 'playbook',
  sql: `
-- 剧本运行：驱动某个事务按步骤推进；needs 只问一次
CREATE TABLE playbook_run (
  id             TEXT PRIMARY KEY,
  household_id   TEXT NOT NULL REFERENCES household(id),
  member_id      TEXT NOT NULL REFERENCES member(id),
  playbook_id    TEXT NOT NULL,
  matter_id      TEXT,
  status         TEXT NOT NULL DEFAULT 'running',
  step_index     INTEGER NOT NULL DEFAULT 0,
  inputs_json    TEXT NOT NULL DEFAULT '{}',
  asked_json     TEXT NOT NULL DEFAULT '[]',
  created_at     TEXT NOT NULL,
  updated_at     TEXT NOT NULL
);
CREATE INDEX playbook_run_matter ON playbook_run(household_id, matter_id);

-- 同类事务第 3 次出现时生成的剧本草稿，等主人批准
CREATE TABLE playbook_draft (
  id             TEXT PRIMARY KEY,
  household_id   TEXT NOT NULL REFERENCES household(id),
  kind           TEXT NOT NULL,
  yaml           TEXT NOT NULL,
  status         TEXT NOT NULL DEFAULT 'proposed',
  decision_id    TEXT,
  created_at     TEXT NOT NULL
);
CREATE UNIQUE INDEX playbook_draft_kind ON playbook_draft(household_id, kind) WHERE status = 'proposed';

-- 记忆冲突检测：主语 + 属性
ALTER TABLE memory ADD COLUMN subject TEXT;
ALTER TABLE memory ADD COLUMN attribute TEXT;
CREATE INDEX memory_subject ON memory(household_id, subject, attribute);
`,
};
