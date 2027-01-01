import type { Migration } from '../migrations.js';

/** 需求 12.3 放手档位统计；需求 18.3 / 18.4 模型用量与费用。 */
export const v17AutonomyCost: Migration = {
  version: 17,
  name: 'autonomy_cost',
  sql: `
-- 放手档位：每类事情一行；category 为 'default' 表示全局
CREATE TABLE autonomy_level (
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  category      TEXT NOT NULL,
  level         INTEGER NOT NULL DEFAULT 2,
  updated_at    TEXT NOT NULL,
  PRIMARY KEY (household_id, member_id, category)
);

-- 连续原样确认 / 被撤销的次数（升档提议与降档依据）
CREATE TABLE autonomy_stat (
  household_id   TEXT NOT NULL REFERENCES household(id),
  member_id      TEXT NOT NULL REFERENCES member(id),
  category       TEXT NOT NULL,
  streak         INTEGER NOT NULL DEFAULT 0,
  approvals      INTEGER NOT NULL DEFAULT 0,
  undos          INTEGER NOT NULL DEFAULT 0,
  proposed_at    TEXT,
  updated_at     TEXT NOT NULL,
  PRIMARY KEY (household_id, member_id, category)
);

-- 每次模型调用的用量与估算费用（按月汇总）
CREATE TABLE model_usage (
  id              TEXT PRIMARY KEY,
  household_id    TEXT NOT NULL REFERENCES household(id),
  member_id       TEXT,
  turn_id         TEXT,
  tier            TEXT NOT NULL,
  model           TEXT NOT NULL,
  prompt_tokens   INTEGER NOT NULL DEFAULT 0,
  output_tokens   INTEGER NOT NULL DEFAULT 0,
  cost_cny        REAL NOT NULL DEFAULT 0,
  created_at      TEXT NOT NULL
);
CREATE INDEX model_usage_month ON model_usage(household_id, created_at);

-- 每轮轨迹补充费用与 Result_Card（需求 18.3、20.1）
ALTER TABLE turn_trace ADD COLUMN cost_cny REAL NOT NULL DEFAULT 0;
ALTER TABLE turn_trace ADD COLUMN prompt_tokens INTEGER NOT NULL DEFAULT 0;
ALTER TABLE turn_trace ADD COLUMN output_tokens INTEGER NOT NULL DEFAULT 0;
ALTER TABLE turn_trace ADD COLUMN result_card_json TEXT;
`,
};
