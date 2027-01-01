import type { Migration } from '../migrations.js';

/**
 * 需求 17.5：执行权租约；需求 15：提醒触发记录（AlarmMirror 回报与漏发检测）。
 */
export const v20Lease: Migration = {
  version: 20,
  name: 'lease',
  sql: `
-- 执行权租约：steward / deadline / rhythm 三项各一行，持有者定期续约
CREATE TABLE executor_lease (
  name        TEXT PRIMARY KEY,
  holder      TEXT NOT NULL,
  expires_at  TEXT NOT NULL,
  updated_at  TEXT NOT NULL
);

-- 本机闹钟镜像的触发回报：reminder_id / matter_id:stage 去重
CREATE TABLE reminder_fire (
  key           TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  due_at        TEXT NOT NULL,
  source        TEXT NOT NULL CHECK (source IN ('mirror','server','backfill')),
  fired_at      TEXT NOT NULL
);
CREATE INDEX reminder_fire_due ON reminder_fire(household_id, due_at);

-- 漏发记录（诊断页）
CREATE TABLE reminder_miss (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  key           TEXT NOT NULL,
  due_at        TEXT NOT NULL,
  detected_at   TEXT NOT NULL
);
`,
};
