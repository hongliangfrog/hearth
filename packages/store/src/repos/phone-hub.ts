import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import { compareHlc } from '../replication.js';
import type { Scope } from './memories.js';

/**
 * 手机 → 家里的副本与加密备份（契约 X3：contracts/x3/replica-push.request.schema.json、backup-*.schema.json）。
 * 手机是主本（决策 D5）：这里只接收、不改写；同一行 HLC 大者胜，旧的记 stale。
 */
export type ReplicaTable = 'rec' | 'chunk' | 'audit';

export interface ReplicaOp {
  opId: string;
  hlc: string;
  tbl: ReplicaTable;
  pk: string;
  kind: 'upsert' | 'delete';
  row: Record<string, unknown> | null;
}

export interface ReplicaPushResult {
  accepted: number;
  duplicate: number;
  stale: number;
  pruned: number;
  rejected: Array<{ opId: string; reason: string }>;
}

export interface ReplicaRow {
  tbl: ReplicaTable;
  pk: string;
  hlc: string;
  row: Record<string, unknown>;
  updatedAt: string;
}

export interface BackupMeta {
  v: 1;
  alg: 'A256GCM';
  ivB64: string;
  createdAt: string;
  plainBytes: number;
  sha256OfCipher: string;
  deviceId?: string;
}

const KEEP_BACKUPS = 7;

export class PhoneHubRepo {
  constructor(private readonly db: Db) {}

  /**
   * 一批副本操作在一个事务里应用。令牌决定成员（不信请求体）；live 给出时，副本里本机已经没有的行一并删除（不含 audit）。
   */
  push(scope: Scope, deviceId: string, ops: ReplicaOp[], live?: Partial<Record<'rec' | 'chunk', string[]>>): ReplicaPushResult {
    const res: ReplicaPushResult = { accepted: 0, duplicate: 0, stale: 0, pruned: 0, rejected: [] };
    const now = nowIso();
    const seen = this.db.prepare<[string], { op_id: string }>('SELECT op_id FROM phone_replica_op WHERE op_id = ?');
    const markSeen = this.db.prepare('INSERT OR IGNORE INTO phone_replica_op (op_id, member_id, at) VALUES (?, ?, ?)');
    const current = this.db.prepare<[string, string, string], { hlc: string }>(
      'SELECT hlc FROM phone_replica WHERE member_id = ? AND tbl = ? AND pk = ?',
    );
    const upsert = this.db.prepare(
      `INSERT INTO phone_replica (household_id, member_id, tbl, pk, hlc, device_id, deleted, row_json, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (member_id, tbl, pk) DO UPDATE SET hlc = excluded.hlc, device_id = excluded.device_id,
         deleted = excluded.deleted, row_json = excluded.row_json, updated_at = excluded.updated_at`,
    );
    this.db.transaction(() => {
      for (const op of ops) {
        if (seen.get(op.opId)) {
          res.duplicate++;
          continue;
        }
        if (op.tbl === 'audit' && op.kind !== 'upsert') {
          res.rejected.push({ opId: op.opId, reason: 'audit 只能追加' });
          continue;
        }
        const cur = current.get(scope.memberId, op.tbl, op.pk);
        markSeen.run(op.opId, scope.memberId, now);
        if (cur && compareHlc(cur.hlc, op.hlc) >= 0) {
          res.stale++;
          continue;
        }
        upsert.run(
          scope.householdId,
          scope.memberId,
          op.tbl,
          op.pk,
          op.hlc,
          deviceId,
          op.kind === 'delete' ? 1 : 0,
          op.kind === 'delete' ? null : JSON.stringify(op.row ?? {}),
          now,
        );
        res.accepted++;
      }
      for (const tbl of ['rec', 'chunk'] as const) {
        const keep = live?.[tbl];
        if (!keep) continue;
        const keepSet = new Set(keep);
        const rows = this.db
          .prepare<[string, string], { pk: string }>('SELECT pk FROM phone_replica WHERE member_id = ? AND tbl = ? AND deleted = 0')
          .all(scope.memberId, tbl);
        const del = this.db.prepare(
          'UPDATE phone_replica SET deleted = 1, row_json = NULL, updated_at = ? WHERE member_id = ? AND tbl = ? AND pk = ?',
        );
        for (const r of rows) {
          if (!keepSet.has(r.pk)) {
            del.run(now, scope.memberId, tbl, r.pk);
            res.pruned++;
          }
        }
      }
      this.db
        .prepare(
          `INSERT INTO phone_replica_push (member_id, device_id, at) VALUES (?, ?, ?)
           ON CONFLICT (member_id) DO UPDATE SET device_id = excluded.device_id, at = excluded.at`,
        )
        .run(scope.memberId, deviceId, now);
      // 见过的 opId 只留 30 天（手机重推窗口远小于这个）
      this.db.prepare("DELETE FROM phone_replica_op WHERE at < datetime('now', '-30 days')").run();
    })();
    return res;
  }

  status(scope: Scope): { tables: Record<string, { count: number; maxHlc: string | null }>; lastPushAt: string | null } {
    const rows = this.db
      .prepare<[string], { tbl: string; n: number; max_hlc: string | null }>(
        'SELECT tbl, COUNT(*) AS n, MAX(hlc) AS max_hlc FROM phone_replica WHERE member_id = ? AND deleted = 0 GROUP BY tbl',
      )
      .all(scope.memberId);
    const tables: Record<string, { count: number; maxHlc: string | null }> = {
      rec: { count: 0, maxHlc: null },
      chunk: { count: 0, maxHlc: null },
      audit: { count: 0, maxHlc: null },
    };
    for (const r of rows) tables[r.tbl] = { count: r.n, maxHlc: r.max_hlc };
    const last = this.db.prepare<[string], { at: string }>('SELECT at FROM phone_replica_push WHERE member_id = ?').get(scope.memberId);
    return { tables, lastPushAt: last?.at ?? null };
  }

  /** 副本里的有效行（I1 导出、家庭功能读取用）。sinceHlc 只取更新的；按 HLC 升序。 */
  rows(householdId: string, opts: { tbl?: ReplicaTable; sinceHlc?: string; limit?: number } = {}): Array<ReplicaRow & { memberId: string }> {
    const where = ['household_id = ?', 'deleted = 0'];
    const args: unknown[] = [householdId];
    if (opts.tbl) {
      where.push('tbl = ?');
      args.push(opts.tbl);
    }
    if (opts.sinceHlc) {
      where.push('hlc > ?');
      args.push(opts.sinceHlc);
    }
    args.push(opts.limit ?? 10_000);
    return this.db
      .prepare<unknown[], { member_id: string; tbl: ReplicaTable; pk: string; hlc: string; row_json: string; updated_at: string }>(
        `SELECT member_id, tbl, pk, hlc, row_json, updated_at FROM phone_replica WHERE ${where.join(' AND ')} ORDER BY hlc LIMIT ?`,
      )
      .all(...args)
      .map((r) => ({ memberId: r.member_id, tbl: r.tbl, pk: r.pk, hlc: r.hlc, row: JSON.parse(r.row_json) as Record<string, unknown>, updatedAt: r.updated_at }));
  }

  cursor(name: string): string | undefined {
    return this.db.prepare<[string], { value: string }>('SELECT value FROM phone_hub_cursor WHERE name = ?').get(name)?.value;
  }

  setCursor(name: string, value: string): void {
    this.db
      .prepare('INSERT INTO phone_hub_cursor (name, value, updated_at) VALUES (?, ?, ?) ON CONFLICT (name) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at')
      .run(name, value, nowIso());
  }

  // ---------------------------------------------------------------- 备份密钥托管与密文
  putKey(memberId: string, key: { alg: string; keyB64: string; createdAt: string }): void {
    this.db
      .prepare(
        `INSERT INTO phone_backup_key (member_id, alg, key_b64, created_at, stored_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT (member_id) DO UPDATE SET alg = excluded.alg, key_b64 = excluded.key_b64,
           created_at = excluded.created_at, stored_at = excluded.stored_at`,
      )
      .run(memberId, key.alg, key.keyB64, key.createdAt, nowIso());
  }

  getKey(memberId: string): { alg: string; keyB64: string; createdAt: string } | undefined {
    const r = this.db
      .prepare<[string], { alg: string; key_b64: string; created_at: string }>('SELECT alg, key_b64, created_at FROM phone_backup_key WHERE member_id = ?')
      .get(memberId);
    return r ? { alg: r.alg, keyB64: r.key_b64, createdAt: r.created_at } : undefined;
  }

  putBackup(scope: Scope, meta: BackupMeta, cipher: Buffer): { id: string; kept: number } {
    const id = newId('pbk');
    this.db.transaction(() => {
      this.db
        .prepare('INSERT INTO phone_backup (id, household_id, member_id, meta_json, cipher, bytes, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)')
        .run(id, scope.householdId, scope.memberId, JSON.stringify(meta), cipher, cipher.length, nowIso());
      this.db
        .prepare(
          `DELETE FROM phone_backup WHERE member_id = ? AND id NOT IN
             (SELECT id FROM phone_backup WHERE member_id = ? ORDER BY created_at DESC, rowid DESC LIMIT ?)`,
        )
        .run(scope.memberId, scope.memberId, KEEP_BACKUPS);
    })();
    const kept = this.db.prepare<[string], { n: number }>('SELECT COUNT(*) AS n FROM phone_backup WHERE member_id = ?').get(scope.memberId)?.n ?? 0;
    return { id, kept };
  }

  latestBackup(memberId: string): { id: string; meta: BackupMeta; cipher: Buffer; createdAt: string } | undefined {
    const r = this.db
      .prepare<[string], { id: string; meta_json: string; cipher: Buffer | Uint8Array; created_at: string }>(
        'SELECT id, meta_json, cipher, created_at FROM phone_backup WHERE member_id = ? ORDER BY created_at DESC, rowid DESC LIMIT 1',
      )
      .get(memberId);
    return r ? { id: r.id, meta: JSON.parse(r.meta_json) as BackupMeta, cipher: Buffer.from(r.cipher), createdAt: r.created_at } : undefined;
  }

  listBackups(memberId: string): Array<{ id: string; meta: BackupMeta; bytes: number; createdAt: string }> {
    return this.db
      .prepare<[string], { id: string; meta_json: string; bytes: number; created_at: string }>(
        'SELECT id, meta_json, bytes, created_at FROM phone_backup WHERE member_id = ? ORDER BY created_at DESC, rowid DESC',
      )
      .all(memberId)
      .map((r) => ({ id: r.id, meta: JSON.parse(r.meta_json) as BackupMeta, bytes: r.bytes, createdAt: r.created_at }));
  }
}
