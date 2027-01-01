import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/**
 * 手机离线期间排队、联网后回放的操作（docs/shengji/UPGRADE_REQUIREMENTS.md D-3b）。
 *
 * 端侧模型只解析、只排队，不执行写操作；回放时每条操作都走与在线完全相同的入口
 * （capture / reminder / signals），因此授权、审计照常生效。
 * 幂等由 client_op_id 保证：手机为每条离线操作生成一个 UUID，重放只执行一次。
 */
export type SyncOpKind = 'reminder' | 'capture' | 'signals';

export interface SyncOp {
  clientOpId: string;
  kind: SyncOpKind;
  payload: Record<string, unknown>;
  result: unknown;
  createdAt: string;
}

interface Row {
  client_op_id: string;
  kind: string;
  payload_json: string;
  result_json: string | null;
  created_at: string;
}

export class SyncOpRepo {
  constructor(private readonly db: Db) {}

  /**
   * 登记一条待回放操作。返回 false 表示同一 client_op_id 已经处理过（重放），
   * 调用方应跳过并直接返回已存的结果。
   */
  claim(
    scope: Scope,
    clientOpId: string,
    kind: SyncOpKind,
    payload: Record<string, unknown>,
  ): boolean {
    return (
      this.db
        .prepare(
          `INSERT OR IGNORE INTO sync_op (id, household_id, owner_member_id, client_op_id, kind, payload_json, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?)`,
        )
        .run(
          newId('sop'),
          scope.householdId,
          scope.memberId,
          clientOpId,
          kind,
          JSON.stringify(payload),
          nowIso(),
        ).changes > 0
    );
  }

  /** 回放成功后存下结果（同一 client_op_id 重放时原样返回）。 */
  finish(scope: Scope, clientOpId: string, result: unknown): void {
    this.db
      .prepare(
        'UPDATE sync_op SET result_json = ? WHERE household_id = ? AND owner_member_id = ? AND client_op_id = ?',
      )
      .run(JSON.stringify(result ?? null), scope.householdId, scope.memberId, clientOpId);
  }

  /** 已处理过的操作及其结果（手机据此对账：本地队列里的哪些已经生效）。 */
  list(scope: Scope, limit = 200): SyncOp[] {
    return this.db
      .prepare<[string, string, number], Row>(
        `SELECT client_op_id, kind, payload_json, result_json, created_at FROM sync_op
         WHERE household_id = ? AND owner_member_id = ? ORDER BY created_at DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => ({
        clientOpId: r.client_op_id,
        kind: r.kind as SyncOpKind,
        payload: JSON.parse(r.payload_json) as Record<string, unknown>,
        result: r.result_json ? (JSON.parse(r.result_json) as unknown) : null,
        createdAt: r.created_at,
      }));
  }

  /**
   * 原子回放：登记 → 执行 → 记结果在同一个事务里完成。
   * 任何一步失败都整体回滚，重放时从头再来；不会出现“登记了但没执行”的中间态。
   */
  replay<T>(
    scope: Scope,
    op: { clientOpId: string; kind: SyncOpKind; payload: Record<string, unknown> },
    run: () => T,
  ): { replayed: boolean; result: T | unknown } {
    return this.db.transaction(() => {
      const existing = this.db
        .prepare<
          [string, string, string],
          { result_json: string | null }
        >('SELECT result_json FROM sync_op WHERE household_id = ? AND owner_member_id = ? AND client_op_id = ?')
        .get(scope.householdId, scope.memberId, op.clientOpId);
      if (existing) {
        return {
          replayed: true,
          result: existing.result_json ? (JSON.parse(existing.result_json) as unknown) : null,
        };
      }
      this.claim(scope, op.clientOpId, op.kind, op.payload);
      const result = run();
      this.finish(scope, op.clientOpId, result);
      return { replayed: false, result };
    })();
  }
}
