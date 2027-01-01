import type { Migration } from '../migrations.js';

/**
 * 需求 17：两个核心之间的复制。
 * - oplog：每次写入追加一条（触发器在同一事务里写，见 replication.ts 的 installReplicationTriggers）；
 * - hlc_state：本节点 ID、混合逻辑时钟、复制开关、"正在应用远端操作"标记（用于抑制回声）；
 * - repl_cursor：对每个对端已推送 / 已拉取到哪里；
 * - repl_field_clock：按字段的最后写入时钟，用于字段级 LWW。
 */
export const v19Replication: Migration = {
  version: 19,
  name: 'replication',
  sql: `
CREATE TABLE hlc_state (
  id          INTEGER PRIMARY KEY CHECK (id = 1),
  node_id     TEXT NOT NULL,
  wall_ms     INTEGER NOT NULL DEFAULT 0,
  counter     INTEGER NOT NULL DEFAULT 0,
  enabled     INTEGER NOT NULL DEFAULT 0,
  applying    INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE oplog (
  seq         INTEGER PRIMARY KEY AUTOINCREMENT,
  op_id       TEXT NOT NULL UNIQUE,
  node_id     TEXT NOT NULL,
  hlc         TEXT NOT NULL,
  tbl         TEXT NOT NULL,
  pk_json     TEXT NOT NULL,
  kind        TEXT NOT NULL CHECK (kind IN ('upsert','delete')),
  row_json    TEXT,
  changed_json TEXT,
  created_at  TEXT NOT NULL
);
CREATE INDEX oplog_node_seq ON oplog(node_id, seq);
CREATE INDEX oplog_tbl ON oplog(tbl, hlc);

CREATE TABLE repl_cursor (
  peer_id     TEXT NOT NULL,
  direction   TEXT NOT NULL CHECK (direction IN ('push','pull')),
  cursor      INTEGER NOT NULL DEFAULT 0,
  updated_at  TEXT NOT NULL,
  PRIMARY KEY (peer_id, direction)
);

CREATE TABLE repl_field_clock (
  tbl     TEXT NOT NULL,
  pk      TEXT NOT NULL,
  field   TEXT NOT NULL,
  hlc     TEXT NOT NULL,
  PRIMARY KEY (tbl, pk, field)
);

-- 墓碑：删除的行保留一个标记，避免被乱序到达的旧 upsert 复活
CREATE TABLE repl_tombstone (
  tbl   TEXT NOT NULL,
  pk    TEXT NOT NULL,
  hlc   TEXT NOT NULL,
  PRIMARY KEY (tbl, pk)
);

-- 复制冲突记录（管家日志展示）
CREATE TABLE repl_conflict (
  id          TEXT PRIMARY KEY,
  tbl         TEXT NOT NULL,
  pk          TEXT NOT NULL,
  field       TEXT NOT NULL,
  kept_value  TEXT,
  lost_value  TEXT,
  at          TEXT NOT NULL
);
`,
};
