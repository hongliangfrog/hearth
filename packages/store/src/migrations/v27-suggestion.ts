import type { Migration } from '../migrations.js';

/** E4：统一候选池 suggestion 与反馈权重（EVOLUTION_DESIGN §2.4）。 */
export const v27Suggestion: Migration = {
  version: 27,
  name: 'suggestion',
  sql: `
CREATE TABLE suggestion (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  origin        TEXT NOT NULL,
  origin_id     TEXT,
  category      TEXT NOT NULL DEFAULT 'general',
  fingerprint   TEXT NOT NULL,
  title         TEXT NOT NULL,
  payload_json  TEXT NOT NULL DEFAULT '{}',
  loss          INTEGER NOT NULL DEFAULT 2,
  due_at        TEXT,
  confidence    REAL NOT NULL DEFAULT 0.7,
  interrupt     INTEGER NOT NULL DEFAULT 2,
  must_push     INTEGER NOT NULL DEFAULT 0,
  score         REAL NOT NULL DEFAULT 0,
  channel       TEXT NOT NULL DEFAULT 'hold' CHECK (channel IN ('push','today','brief','hold')),
  status        TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending','shown','acted','dismissed','muted','expired')),
  feedback      TEXT,
  created_at    TEXT NOT NULL,
  shown_at      TEXT,
  acted_at      TEXT
);
CREATE UNIQUE INDEX suggestion_fp ON suggestion(household_id, member_id, fingerprint) WHERE status IN ('pending','shown');
CREATE INDEX suggestion_list ON suggestion(household_id, member_id, status, channel, score DESC);

CREATE TABLE suggestion_weight (
  household_id TEXT NOT NULL,
  member_id    TEXT NOT NULL,
  origin       TEXT NOT NULL,
  category     TEXT NOT NULL,
  weight       REAL NOT NULL DEFAULT 1.0,
  updated_at   TEXT NOT NULL,
  PRIMARY KEY (household_id, member_id, origin, category)
);
`,
};
