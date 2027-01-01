import type { Migration } from '../migrations.js';

/**
 * R06 M0：待确认去重（缺陷 2）与后台任务抗重启（A-P0-4）。
 *   pending_action.dedupe_key —— 同一成员、同一工具、同一语义键的待确认只留一条；
 *   butler_task.interrupted_count —— 重启中断的任务最多自动重排一次，第二次才标失败。
 */
export const v21Dedupe: Migration = {
  version: 21,
  name: 'dedupe',
  sql: `
ALTER TABLE pending_action ADD COLUMN dedupe_key TEXT;
CREATE INDEX pending_dedupe ON pending_action(household_id, member_id, tool, dedupe_key, status);
ALTER TABLE butler_task ADD COLUMN interrupted_count INTEGER NOT NULL DEFAULT 0;
`,
};
