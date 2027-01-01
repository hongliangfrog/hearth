import type { Migration } from '../migrations.js';

/**
 * 系统收敛 P2（契约 X3）：家里的 Hearth 作为手机的「家庭枢纽」。
 *
 * - phone_replica：手机用户数据的副本（手机是主本，决策 D5）。按 (成员, 表, 主键) 一行，HLC 大者胜。
 *   tbl = rec（管家记录）/ chunk（资料片段）/ audit（大模型调用摘要，只追加，不含任何正文）。
 * - phone_replica_op：见过的 opId（重放幂等）。
 * - phone_backup_key：手机备份密钥的托管（决策 D2：手机 Keystore 里一份，这里一份；只有管理员令牌能读写）。
 * - phone_backup：加密后的整机备份（AES-256-GCM，这里只存密文和元数据），每个成员保留最近 7 份。
 * - phone_hub_cursor：下游导出（I1）的游标。
 */
export const v30PhoneHub: Migration = {
  version: 30,
  name: 'phone_hub',
  sql: `
CREATE TABLE phone_replica (
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  tbl           TEXT NOT NULL CHECK (tbl IN ('rec','chunk','audit')),
  pk            TEXT NOT NULL,
  hlc           TEXT NOT NULL,
  device_id     TEXT NOT NULL,
  deleted       INTEGER NOT NULL DEFAULT 0,
  row_json      TEXT,
  updated_at    TEXT NOT NULL,
  PRIMARY KEY (member_id, tbl, pk)
);
CREATE INDEX phone_replica_hlc ON phone_replica(member_id, tbl, hlc);
CREATE TABLE phone_replica_op (
  op_id         TEXT PRIMARY KEY,
  member_id     TEXT NOT NULL REFERENCES member(id),
  at            TEXT NOT NULL
);
CREATE TABLE phone_replica_push (
  member_id     TEXT PRIMARY KEY REFERENCES member(id),
  device_id     TEXT NOT NULL,
  at            TEXT NOT NULL
);
CREATE TABLE phone_backup_key (
  member_id     TEXT PRIMARY KEY REFERENCES member(id),
  alg           TEXT NOT NULL,
  key_b64       TEXT NOT NULL,
  created_at    TEXT NOT NULL,
  stored_at     TEXT NOT NULL
);
CREATE TABLE phone_backup (
  id            TEXT PRIMARY KEY,
  household_id  TEXT NOT NULL REFERENCES household(id),
  member_id     TEXT NOT NULL REFERENCES member(id),
  meta_json     TEXT NOT NULL,
  cipher        BLOB NOT NULL,
  bytes         INTEGER NOT NULL,
  created_at    TEXT NOT NULL
);
CREATE INDEX phone_backup_member ON phone_backup(member_id, created_at);
-- 下游导出的游标（I1 训练数据导出等）：名字 → HLC
CREATE TABLE phone_hub_cursor (
  name          TEXT PRIMARY KEY,
  value         TEXT NOT NULL,
  updated_at    TEXT NOT NULL
);
`,
};
