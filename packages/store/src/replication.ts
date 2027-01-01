import { newId } from '@hearth/core';
import type { Db } from './db.js';

/*
 * 两核复制（需求 17，迁移 v19）。
 *
 * - 写入捕获：触发器在同一事务里追加 oplog（带混合逻辑时钟 HLC），不改任何业务代码；
 * - 合并规则：可变表按字段 LWW（HLC 大者胜），追加型表按主键去重，删除用墓碑；
 * - 乱序 / 重复安全：apply 是幂等且与到达顺序无关的（同一批操作任意顺序应用结果相同）；
 * - 接收端授权过滤：只接受白名单表、只接受本家庭的行，身份列（主键、household_id）不被远端改写；
 * - 不复制：令牌、设备命令队列、向量、全文索引、迁移表（各端自己维护）。
 */

export type ReplMode = 'lww' | 'append';

interface TableSpec {
  mode: ReplMode;
  /** 没有 household_id 列的表：通过父表判断所属家庭 */
  parent?: { column: string; table: string };
}

/** 复制白名单。全部是单列主键 id。 */
export const REPLICATED_TABLES: Readonly<Record<string, TableSpec>> = {
  memory: { mode: 'lww' },
  reminder: { mode: 'lww' },
  matter: { mode: 'lww' },
  matter_event: { mode: 'append' },
  fin_txn: { mode: 'lww' },
  butler_log: { mode: 'append' },
  conversation: { mode: 'lww' },
  message: { mode: 'append', parent: { column: 'conversation_id', table: 'conversation' } },
  plan: { mode: 'lww' },
  routine: { mode: 'lww' },
  user_trait: { mode: 'lww' },
  decision_memo: { mode: 'lww' },
  insight: { mode: 'lww' },
  review: { mode: 'lww' },
};

/** 永远不被远端改写的列。 */
const IDENTITY = new Set(['id', 'household_id']);

export interface ReplOp {
  opId: string;
  nodeId: string;
  hlc: string;
  tbl: string;
  pk: string;
  kind: 'upsert' | 'delete';
  row: Record<string, unknown> | null;
  /** upsert 中实际被改动的字段；null 表示整行（新建） */
  changed: string[] | null;
  createdAt: string;
}

export interface ReplConflict {
  tbl: string;
  pk: string;
  field: string;
  kept: unknown;
  lost: unknown;
}

export interface ApplyResult {
  applied: number;
  skipped: number;
  rejected: number;
  conflicts: ReplConflict[];
}

// ---------------------------------------------------------------------------
// HLC：13 位毫秒 - 5 位计数 - 节点 ID。字符串字典序即时间序。
// ---------------------------------------------------------------------------

export function compareHlc(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

export function formatHlc(wallMs: number, counter: number, nodeId: string): string {
  return `${String(wallMs).padStart(13, '0')}-${String(counter).padStart(5, '0')}-${nodeId}`;
}

const wallOf = (hlc: string): number => Number.parseInt(hlc.slice(0, 13), 10) || 0;

interface StateRow {
  node_id: string;
  wall_ms: number;
  counter: number;
  enabled: number;
  applying: number;
}

/** 确保状态行存在（复制未启用时也可以调用）。返回本节点 ID。 */
export function ensureReplicationState(db: Db, nodeId?: string): string {
  const row = db.prepare<[], StateRow>('SELECT * FROM hlc_state WHERE id = 1').get();
  if (row) return row.node_id;
  const id = nodeId ?? newId('node').replace('node_', 'n').slice(0, 13);
  db.prepare('INSERT INTO hlc_state (id, node_id, wall_ms, counter, enabled, applying) VALUES (1, ?, 0, 0, 0, 0)').run(id);
  return id;
}

export function replicationNodeId(db: Db): string {
  return ensureReplicationState(db);
}

export function replicationEnabled(db: Db): boolean {
  return (db.prepare<[], { enabled: number }>('SELECT enabled FROM hlc_state WHERE id = 1').get()?.enabled ?? 0) === 1;
}

// ---------------------------------------------------------------------------
// 触发器
// ---------------------------------------------------------------------------

const NOW_MS = `CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)`;
const GUARD = `WHEN (SELECT enabled FROM hlc_state WHERE id = 1) = 1 AND (SELECT applying FROM hlc_state WHERE id = 1) = 0`;

function columnsOf(db: Db, tbl: string): string[] {
  return db.prepare<[], { name: string }>(`PRAGMA table_info(${tbl})`).all().map((c) => c.name);
}

const quote = (s: string): string => `'${s.replaceAll("'", "''")}'`;

function tableExists(db: Db, tbl: string): boolean {
  return !!db.prepare("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?").get(tbl);
}

function triggerSql(tbl: string, cols: string[], kind: 'ai' | 'au' | 'ad'): string {
  const ref = kind === 'ad' ? 'old' : 'new';
  const rowJson = `json_object(${cols.map((c) => `${quote(c)}, ${ref}.${c}`).join(', ')})`;
  const opKind = kind === 'ad' ? 'delete' : 'upsert';
  const changed =
    kind === 'au'
      ? `json_array(${cols.map((c) => `CASE WHEN new.${c} IS NOT old.${c} THEN ${quote(c)} END`).join(', ')})`
      : 'NULL';
  const event = kind === 'ai' ? 'INSERT' : kind === 'au' ? 'UPDATE' : 'DELETE';
  return `
CREATE TRIGGER repl_${tbl}_${kind} AFTER ${event} ON ${tbl} ${GUARD}
BEGIN
  UPDATE hlc_state SET
    counter = CASE WHEN ${NOW_MS} > wall_ms THEN 0 ELSE counter + 1 END,
    wall_ms = MAX(wall_ms, ${NOW_MS})
  WHERE id = 1;
  INSERT INTO oplog (op_id, node_id, hlc, tbl, pk_json, kind, row_json, changed_json, created_at)
  SELECT node_id || ':' || lower(hex(randomblob(8))), node_id,
         printf('%013d-%05d-%s', wall_ms, counter, node_id),
         ${quote(tbl)}, json_object('id', ${ref}.id), ${quote(opKind)},
         ${kind === 'ad' ? 'NULL' : rowJson}, ${changed}, strftime('%Y-%m-%dT%H:%M:%fZ', 'now')
  FROM hlc_state WHERE id = 1;
END;`;
}

/** 安装（重装）捕获触发器。表结构变化（新迁移加列）后再次调用即可。 */
export function installReplicationTriggers(db: Db): void {
  db.transaction(() => {
    for (const [tbl, spec] of Object.entries(REPLICATED_TABLES)) {
      for (const k of ['ai', 'au', 'ad']) db.exec(`DROP TRIGGER IF EXISTS repl_${tbl}_${k}`);
      if (!tableExists(db, tbl)) continue;
      const cols = columnsOf(db, tbl);
      db.exec(triggerSql(tbl, cols, 'ai'));
      if (spec.mode === 'lww') {
        db.exec(triggerSql(tbl, cols, 'au'));
        db.exec(triggerSql(tbl, cols, 'ad'));
      }
    }
  })();
}

/** 开启复制：创建状态、安装触发器。首次开启时，把已有数据作为本节点的"初始写入"补进 oplog。 */
export function enableReplication(db: Db, nodeId?: string): string {
  const id = ensureReplicationState(db, nodeId);
  const first = (db.prepare<[], { n: number }>('SELECT COUNT(*) n FROM oplog').get()?.n ?? 0) === 0;
  db.prepare('UPDATE hlc_state SET enabled = 1 WHERE id = 1').run();
  installReplicationTriggers(db);
  if (first) backfillOplog(db);
  return id;
}

export function disableReplication(db: Db): void {
  ensureReplicationState(db);
  db.prepare('UPDATE hlc_state SET enabled = 0 WHERE id = 1').run();
}

/** 把已有行作为 upsert 补进 oplog（每行一条，HLC 用当前时钟递增）。 */
function backfillOplog(db: Db): void {
  db.transaction(() => {
    for (const tbl of Object.keys(REPLICATED_TABLES)) {
      if (!tableExists(db, tbl)) continue;
      const rows = db.prepare<[], Record<string, unknown>>(`SELECT * FROM ${tbl}`).all();
      for (const row of rows) {
        const hlc = nextHlc(db);
        const st = db.prepare<[], StateRow>('SELECT * FROM hlc_state WHERE id = 1').get();
        if (!st) throw new Error('hlc_state 未初始化');
        db.prepare(
          `INSERT INTO oplog (op_id, node_id, hlc, tbl, pk_json, kind, row_json, changed_json, created_at)
           VALUES (?, ?, ?, ?, ?, 'upsert', ?, NULL, ?)`,
        ).run(`${st.node_id}:${newId('b').slice(2, 14)}`, st.node_id, hlc, tbl, JSON.stringify({ id: row['id'] }), JSON.stringify(row), new Date().toISOString());
      }
    }
  })();
}

/** 取下一个本地 HLC 并落盘。 */
export function nextHlc(db: Db, nowMs = Date.now()): string {
  ensureReplicationState(db);
  const st = db.prepare<[], StateRow>('SELECT * FROM hlc_state WHERE id = 1').get();
  if (!st) throw new Error('hlc_state 未初始化');
  const wall = Math.max(st.wall_ms, nowMs);
  const counter = nowMs > st.wall_ms ? 0 : st.counter + 1;
  db.prepare('UPDATE hlc_state SET wall_ms = ?, counter = ? WHERE id = 1').run(wall, counter);
  return formatHlc(wall, counter, st.node_id);
}

// ---------------------------------------------------------------------------
// 读取本地操作
// ---------------------------------------------------------------------------

interface OpRow {
  seq: number;
  op_id: string;
  node_id: string;
  hlc: string;
  tbl: string;
  pk_json: string;
  kind: 'upsert' | 'delete';
  row_json: string | null;
  changed_json: string | null;
  created_at: string;
}

const toOp = (r: OpRow): ReplOp => ({
  opId: r.op_id,
  nodeId: r.node_id,
  hlc: r.hlc,
  tbl: r.tbl,
  pk: String((JSON.parse(r.pk_json) as { id: unknown }).id),
  kind: r.kind,
  row: r.row_json ? (JSON.parse(r.row_json) as Record<string, unknown>) : null,
  changed: r.changed_json ? (JSON.parse(r.changed_json) as Array<string | null>).filter((x): x is string => !!x) : null,
  createdAt: r.created_at,
});

/** 本节点在 afterSeq 之后产生的操作（推送用）。lastSeq 为本批最大序号。 */
export function readLocalOps(db: Db, afterSeq: number, limit = 500): { ops: ReplOp[]; lastSeq: number } {
  const node = ensureReplicationState(db);
  const rows = db
    .prepare<[string, number, number], OpRow>('SELECT * FROM oplog WHERE node_id = ? AND seq > ? ORDER BY seq LIMIT ?')
    .all(node, afterSeq, limit);
  return { ops: rows.map(toOp), lastSeq: rows.at(-1)?.seq ?? afterSeq };
}

export function getCursor(db: Db, peerId: string, direction: 'push' | 'pull'): number {
  return (
    db
      .prepare<[string, string], { cursor: number }>('SELECT cursor FROM repl_cursor WHERE peer_id = ? AND direction = ?')
      .get(peerId, direction)?.cursor ?? 0
  );
}

export function setCursor(db: Db, peerId: string, direction: 'push' | 'pull', cursor: number): void {
  db.prepare(
    `INSERT INTO repl_cursor (peer_id, direction, cursor, updated_at) VALUES (?, ?, ?, ?)
     ON CONFLICT(peer_id, direction) DO UPDATE SET cursor = excluded.cursor, updated_at = excluded.updated_at`,
  ).run(peerId, direction, cursor, new Date().toISOString());
}

/** 清理所有对端都已确认推送过的旧操作（保留 keepDays 天供排查）。 */
export function pruneOplog(db: Db, keepDays = 7, now = new Date()): number {
  const min = db
    .prepare<[], { m: number | null }>("SELECT MIN(cursor) m FROM repl_cursor WHERE direction = 'push'")
    .get()?.m;
  if (min === null || min === undefined) return 0;
  const cutoff = new Date(now.getTime() - keepDays * 86_400_000).toISOString();
  return db.prepare('DELETE FROM oplog WHERE seq <= ? AND created_at < ?').run(min, cutoff).changes;
}

// ---------------------------------------------------------------------------
// 应用远端操作
// ---------------------------------------------------------------------------

export interface ApplyOptions {
  /** 只接受这个家庭的行（接收端授权过滤） */
  householdId: string;
}

/**
 * 应用一批远端操作。同一批操作按任意顺序、重复多次应用，结果相同。
 * 整批在一个事务里；外键检查推迟到提交，所以父子行到达顺序不影响。
 */
export function applyOps(db: Db, ops: readonly ReplOp[], opts: ApplyOptions): ApplyResult {
  const result: ApplyResult = { applied: 0, skipped: 0, rejected: 0, conflicts: [] };
  const state = ensureReplicationState(db);
  const colCache = new Map<string, string[]>();
  const cols = (t: string): string[] => {
    let c = colCache.get(t);
    if (!c) colCache.set(t, (c = columnsOf(db, t)));
    return c;
  };
  const sorted = [...ops].sort((a, b) => compareHlc(a.hlc, b.hlc));

  db.transaction(() => {
    db.pragma('defer_foreign_keys = ON');
    db.prepare('UPDATE hlc_state SET applying = 1 WHERE id = 1').run();
    for (const op of sorted) {
      if (op.nodeId === state) {
        result.skipped++;
        continue;
      }
      const outcome = applyOne(db, op, opts, cols, state, result.conflicts);
      result[outcome]++;
    }
    const maxWall = sorted.reduce((m, o) => Math.max(m, wallOf(o.hlc)), 0);
    if (maxWall > 0) {
      db.prepare('UPDATE hlc_state SET wall_ms = MAX(wall_ms, ?) WHERE id = 1').run(maxWall);
    }
    db.prepare('UPDATE hlc_state SET applying = 0 WHERE id = 1').run();
  })();

  if (result.conflicts.length > 0) recordConflicts(db, result.conflicts);
  return result;
}

function recordConflicts(db: Db, conflicts: ReplConflict[]): void {
  const stmt = db.prepare(
    'INSERT INTO repl_conflict (id, tbl, pk, field, kept_value, lost_value, at) VALUES (?, ?, ?, ?, ?, ?, ?)',
  );
  const at = new Date().toISOString();
  db.transaction(() => {
    for (const c of conflicts.slice(0, 200)) {
      stmt.run(newId('rcf'), c.tbl, c.pk, c.field, JSON.stringify(c.kept ?? null), JSON.stringify(c.lost ?? null), at);
    }
  })();
}

/** 最近的复制冲突（管家日志 / 诊断页展示）。 */
export function recentConflicts(db: Db, limit = 20): Array<ReplConflict & { at: string }> {
  return db
    .prepare<
      [number],
      { tbl: string; pk: string; field: string; kept_value: string | null; lost_value: string | null; at: string }
    >('SELECT tbl, pk, field, kept_value, lost_value, at FROM repl_conflict ORDER BY at DESC LIMIT ?')
    .all(limit)
    .map((r) => ({
      tbl: r.tbl,
      pk: r.pk,
      field: r.field,
      kept: r.kept_value ? JSON.parse(r.kept_value) : null,
      lost: r.lost_value ? JSON.parse(r.lost_value) : null,
      at: r.at,
    }));
}

type Outcome = 'applied' | 'skipped' | 'rejected';

function applyOne(
  db: Db,
  op: ReplOp,
  opts: ApplyOptions,
  cols: (t: string) => string[],
  selfNode: string,
  conflicts: ReplConflict[],
): Outcome {
  const spec = REPLICATED_TABLES[op.tbl];
  if (!spec || !tableExists(db, op.tbl) || !op.pk) return 'rejected';
  const tableCols = cols(op.tbl);

  // 授权：行必须属于本家庭
  if (!belongsToHousehold(db, op, spec, tableCols, opts.householdId)) return 'rejected';

  const existing = db.prepare<[string], Record<string, unknown>>(`SELECT * FROM ${op.tbl} WHERE id = ?`).get(op.pk);
  const tomb = db
    .prepare<[string, string], { hlc: string }>('SELECT hlc FROM repl_tombstone WHERE tbl = ? AND pk = ?')
    .get(op.tbl, op.pk)?.hlc;

  if (op.kind === 'delete') {
    if (spec.mode === 'append') return 'skipped';
    const clock = rowClock(db, op.tbl, op.pk, selfNode);
    const newest = [clock, tomb].filter((x): x is string => !!x).sort(compareHlc).at(-1);
    if (newest && compareHlc(op.hlc, newest) <= 0) {
      if (existing) conflicts.push({ tbl: op.tbl, pk: op.pk, field: '(删除)', kept: '保留较新的修改', lost: '远端删除' });
      return 'skipped';
    }
    if (existing) db.prepare(`DELETE FROM ${op.tbl} WHERE id = ?`).run(op.pk);
    db.prepare(
      `INSERT INTO repl_tombstone (tbl, pk, hlc) VALUES (?, ?, ?)
       ON CONFLICT(tbl, pk) DO UPDATE SET hlc = excluded.hlc WHERE excluded.hlc > repl_tombstone.hlc`,
    ).run(op.tbl, op.pk, op.hlc);
    db.prepare('DELETE FROM repl_field_clock WHERE tbl = ? AND pk = ?').run(op.tbl, op.pk);
    return existing ? 'applied' : 'skipped';
  }

  // upsert
  if (!op.row) return 'rejected';
  if (tomb && compareHlc(tomb, op.hlc) >= 0) return 'skipped';
  if (tomb) db.prepare('DELETE FROM repl_tombstone WHERE tbl = ? AND pk = ?').run(op.tbl, op.pk);

  const rowFields = Object.keys(op.row).filter((f) => tableCols.includes(f));

  if (spec.mode === 'append') {
    if (existing) return 'skipped';
    insertRow(db, op.tbl, op.row, rowFields);
    return 'applied';
  }

  if (!existing) {
    insertRow(db, op.tbl, op.row, rowFields);
    const setClock = db.prepare(
      `INSERT INTO repl_field_clock (tbl, pk, field, hlc) VALUES (?, ?, ?, ?)
       ON CONFLICT(tbl, pk, field) DO UPDATE SET hlc = excluded.hlc WHERE excluded.hlc > repl_field_clock.hlc`,
    );
    for (const f of rowFields) if (!IDENTITY.has(f)) setClock.run(op.tbl, op.pk, f, op.hlc);
    return 'applied';
  }

  const fields = (op.changed ?? rowFields).filter((f) => rowFields.includes(f) && !IDENTITY.has(f));
  const wins: string[] = [];
  for (const f of fields) {
    const clock = fieldClock(db, op.tbl, op.pk, f, selfNode);
    if (!clock || compareHlc(op.hlc, clock) > 0) {
      wins.push(f);
    } else if (!sameValue(existing[f], op.row[f])) {
      conflicts.push({ tbl: op.tbl, pk: op.pk, field: f, kept: existing[f], lost: op.row[f] });
    }
  }
  if (wins.length === 0) return 'skipped';
  const assignments = wins.map((f) => `${f} = @${f}`).join(', ');
  const params: Record<string, unknown> = { __id: op.pk };
  for (const f of wins) params[f] = toSqlValue(op.row[f]);
  db.prepare(`UPDATE ${op.tbl} SET ${assignments} WHERE id = @__id`).run(params);
  const setClock = db.prepare(
    `INSERT INTO repl_field_clock (tbl, pk, field, hlc) VALUES (?, ?, ?, ?)
     ON CONFLICT(tbl, pk, field) DO UPDATE SET hlc = excluded.hlc`,
  );
  for (const f of wins) setClock.run(op.tbl, op.pk, f, op.hlc);
  return 'applied';
}

function belongsToHousehold(db: Db, op: ReplOp, spec: TableSpec, tableCols: string[], householdId: string): boolean {
  if (tableCols.includes('household_id')) {
    const claimed = op.row?.['household_id'];
    if (claimed !== undefined) return claimed === householdId;
    // 删除没有行内容：看本地现有行
    const cur = db
      .prepare<[string], { household_id: string }>(`SELECT household_id FROM ${op.tbl} WHERE id = ?`)
      .get(op.pk);
    return !cur || cur.household_id === householdId;
  }
  if (spec.parent) {
    const parentId = op.row?.[spec.parent.column];
    if (typeof parentId !== 'string') {
      const cur = db
        .prepare<[string], Record<string, unknown>>(`SELECT ${spec.parent.column} AS p FROM ${op.tbl} WHERE id = ?`)
        .get(op.pk);
      return !cur;
    }
    const parent = db
      .prepare<[string], { household_id: string }>(`SELECT household_id FROM ${spec.parent.table} WHERE id = ?`)
      .get(parentId);
    // 父行还没到：先放行（外键推迟到提交，整批到齐才生效）
    return !parent || parent.household_id === householdId;
  }
  return false;
}

function insertRow(db: Db, tbl: string, row: Record<string, unknown>, fields: string[]): void {
  const names = fields.join(', ');
  const marks = fields.map((f) => `@${f}`).join(', ');
  const params: Record<string, unknown> = {};
  for (const f of fields) params[f] = toSqlValue(row[f]);
  db.prepare(`INSERT OR IGNORE INTO ${tbl} (${names}) VALUES (${marks})`).run(params);
}

function toSqlValue(v: unknown): unknown {
  if (v === undefined) return null;
  if (typeof v === 'boolean') return v ? 1 : 0;
  if (v !== null && typeof v === 'object') return JSON.stringify(v);
  return v;
}

const sameValue = (a: unknown, b: unknown): boolean => JSON.stringify(a ?? null) === JSON.stringify(toSqlValue(b) ?? null);

/** 字段的有效时钟：远端已应用的字段时钟，和本节点自己最近一次改到该字段的操作，取较大者。 */
function fieldClock(db: Db, tbl: string, pk: string, field: string, selfNode: string): string | undefined {
  const remote = db
    .prepare<[string, string, string], { hlc: string }>('SELECT hlc FROM repl_field_clock WHERE tbl = ? AND pk = ? AND field = ?')
    .get(tbl, pk, field)?.hlc;
  const local = db
    .prepare<[string, string, string, string], { hlc: string | null }>(
      `SELECT MAX(hlc) hlc FROM oplog
       WHERE tbl = ? AND json_extract(pk_json, '$.id') = ? AND node_id = ? AND kind = 'upsert'
         AND (changed_json IS NULL OR instr(changed_json, ?) > 0)`,
    )
    .get(tbl, pk, selfNode, `"${field}"`)?.hlc;
  return [remote, local ?? undefined].filter((x): x is string => !!x).sort(compareHlc).at(-1);
}

/** 整行的有效时钟：所有字段时钟和本地操作的最大值。 */
function rowClock(db: Db, tbl: string, pk: string, selfNode: string): string | undefined {
  const remote = db
    .prepare<[string, string], { hlc: string | null }>('SELECT MAX(hlc) hlc FROM repl_field_clock WHERE tbl = ? AND pk = ?')
    .get(tbl, pk)?.hlc;
  const local = db
    .prepare<[string, string, string], { hlc: string | null }>(
      `SELECT MAX(hlc) hlc FROM oplog WHERE tbl = ? AND json_extract(pk_json, '$.id') = ? AND node_id = ? AND kind = 'upsert'`,
    )
    .get(tbl, pk, selfNode)?.hlc;
  return [remote ?? undefined, local ?? undefined].filter((x): x is string => !!x).sort(compareHlc).at(-1);
}
