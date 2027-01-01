import type { Migration } from '../migrations.js';

/** E5：decision_memo 扩展（EVOLUTION_DESIGN §2.5）。旧的 v1 备忘照常读取。 */
export const v28Decision: Migration = {
  version: 28,
  name: 'decision_v2',
  sql: `
ALTER TABLE decision_memo ADD COLUMN schema_version INTEGER NOT NULL DEFAULT 1;
ALTER TABLE decision_memo ADD COLUMN domain TEXT;
ALTER TABLE decision_memo ADD COLUMN deadline_at TEXT;
ALTER TABLE decision_memo ADD COLUMN followup_at TEXT;
ALTER TABLE decision_memo ADD COLUMN outcome_json TEXT;
ALTER TABLE decision_memo ADD COLUMN review_json TEXT;
ALTER TABLE decision_memo ADD COLUMN reviewed_at TEXT;
CREATE INDEX decision_followup ON decision_memo(household_id, member_id, followup_at) WHERE followup_at IS NOT NULL;
`,
};
