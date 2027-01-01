import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import { storeEvents } from '../events.js';

export type PendingStatus = 'pending' | 'approved' | 'rejected' | 'expired' | 'failed';

export interface PendingAction {
  id: string;
  householdId: string;
  memberId: string;
  engineId: string | null;
  tool: string;
  args: unknown;
  preview: string;
  reason: string;
  status: PendingStatus;
  result: unknown;
  /** 语义去重键（R06 M0）：同一成员同一工具同一键的待确认只保留一条；null 表示该工具不去重。 */
  dedupeKey: string | null;
  createdAt: string;
  expiresAt: string;
  decidedAt: string | null;
}

interface PendingRow {
  id: string;
  household_id: string;
  member_id: string;
  engine_id: string | null;
  tool: string;
  args_json: string;
  preview: string;
  reason: string;
  status: PendingStatus;
  result_json: string | null;
  dedupe_key: string | null;
  created_at: string;
  expires_at: string;
  decided_at: string | null;
}

const toPending = (r: PendingRow): PendingAction => ({
  id: r.id,
  householdId: r.household_id,
  memberId: r.member_id,
  engineId: r.engine_id,
  tool: r.tool,
  args: JSON.parse(r.args_json) as unknown,
  preview: r.preview,
  reason: r.reason,
  status: r.status,
  result: r.result_json ? (JSON.parse(r.result_json) as unknown) : null,
  dedupeKey: r.dedupe_key,
  createdAt: r.created_at,
  expiresAt: r.expires_at,
  decidedAt: r.decided_at,
});

/** 默认 24 小时内未处理的确认自动过期。 */
const DEFAULT_TTL_MS = 24 * 60 * 60 * 1000;

export class PendingActionRepo {
  constructor(private readonly db: Db) {}

  create(input: {
    householdId: string;
    memberId: string;
    engineId: string | null;
    tool: string;
    args: unknown;
    preview: string;
    reason: string;
    dedupeKey?: string | null;
    ttlMs?: number;
  }): PendingAction {
    const now = new Date();
    const row: PendingRow = {
      id: newId('pa'),
      household_id: input.householdId,
      member_id: input.memberId,
      engine_id: input.engineId,
      tool: input.tool,
      args_json: JSON.stringify(input.args),
      preview: input.preview,
      reason: input.reason,
      status: 'pending',
      result_json: null,
      dedupe_key: input.dedupeKey ?? null,
      created_at: now.toISOString(),
      expires_at: new Date(now.getTime() + (input.ttlMs ?? DEFAULT_TTL_MS)).toISOString(),
      decided_at: null,
    };
    this.db
      .prepare(
        `INSERT INTO pending_action (id, household_id, member_id, engine_id, tool, args_json, preview, reason, status, result_json, dedupe_key, created_at, expires_at, decided_at)
         VALUES (@id, @household_id, @member_id, @engine_id, @tool, @args_json, @preview, @reason, @status, @result_json, @dedupe_key, @created_at, @expires_at, @decided_at)`,
      )
      .run(row);
    storeEvents.publish({
      type: 'pending',
      householdId: input.householdId,
      memberId: input.memberId,
    });
    return toPending(row);
  }

  get(householdId: string, id: string): PendingAction | undefined {
    const row = this.db
      .prepare<
        [string, string],
        PendingRow
      >('SELECT * FROM pending_action WHERE id = ? AND household_id = ?')
      .get(id, householdId);
    return row ? toPending(row) : undefined;
  }

  listPending(householdId: string, memberId: string): PendingAction[] {
    this.expireOld();
    return this.db
      .prepare<
        [string, string],
        PendingRow
      >("SELECT * FROM pending_action WHERE household_id = ? AND member_id = ? AND status = 'pending' ORDER BY created_at")
      .all(householdId, memberId)
      .map(toPending);
  }

  /** 同一成员、同一工具、同一语义键、仍在 pending 的那一条（没有返回 undefined）。 */
  findOpenByKey(
    householdId: string,
    memberId: string,
    tool: string,
    key: string,
  ): PendingAction | undefined {
    const row = this.db
      .prepare<[string, string, string, string, string], PendingRow>(
        `SELECT * FROM pending_action
         WHERE household_id = ? AND member_id = ? AND tool = ? AND dedupe_key = ? AND status = 'pending' AND expires_at > ?
         ORDER BY created_at DESC LIMIT 1`,
      )
      .get(householdId, memberId, tool, key, new Date().toISOString());
    return row ? toPending(row) : undefined;
  }

  /**
   * 主人把同一件事又说了一遍：更新已有那一条的参数与预览，不新建。
   * 只在仍处于 pending 时生效，返回更新后的记录（已被决定或不存在时 undefined）。
   */
  refresh(id: string, args: unknown, preview: string): PendingAction | undefined {
    this.db
      .prepare("UPDATE pending_action SET args_json = ?, preview = ? WHERE id = ? AND status = 'pending'")
      .run(JSON.stringify(args), preview, id);
    const row = this.db.prepare<[string], PendingRow>('SELECT * FROM pending_action WHERE id = ?').get(id);
    return row ? toPending(row) : undefined;
  }

  /**
   * 原子地把 pending 改为指定状态。只有仍处于 pending 且未过期时才成功，
   * 防止同一确认被重复执行。
   */
  claim(householdId: string, id: string, status: 'approved' | 'rejected'): boolean {
    const r = this.db
      .prepare(
        "UPDATE pending_action SET status = ?, decided_at = ? WHERE id = ? AND household_id = ? AND status = 'pending' AND expires_at > ?",
      )
      .run(status, nowIso(), id, householdId, nowIso());
    return r.changes > 0;
  }

  setResult(id: string, status: 'approved' | 'failed', result: unknown): void {
    this.db
      .prepare('UPDATE pending_action SET status = ?, result_json = ? WHERE id = ?')
      .run(status, JSON.stringify(result ?? null), id);
  }

  expireOld(): number {
    return this.db
      .prepare(
        "UPDATE pending_action SET status = 'expired' WHERE status = 'pending' AND expires_at <= ?",
      )
      .run(nowIso()).changes;
  }
}
