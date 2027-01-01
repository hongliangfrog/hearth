import type { Logger } from '@hearth/core';
import { errorMessage } from '@hearth/core';
import {
  applyOps,
  enableReplication,
  getCursor,
  pruneOplog,
  readLocalOps,
  recentConflicts,
  replicationNodeId,
  setCursor,
} from '@hearth/store';
import type { ReplOp, Store } from '@hearth/store';

/*
 * 两核复制与执行权租约服务（需求 17、24）。
 *
 * 复制：Hub（家里）与 Edge（手机）互为对端，各自把本地 oplog 推给对方、从对方拉取。
 *   - 推：读本地 oplog 中自己产生的操作（cursor 之后），POST 到对端 /api/v1/repl/push；
 *   - 拉：GET 对端 /api/v1/repl/pull?after=<cursor>，应用后推进 cursor；
 *   - 任何一步失败只记日志，下个间隔再试；对端恢复后 60 秒内会补齐（间隔 ≤ 30s，一次最多 500 条，循环到追平）。
 *
 * 租约：steward / deadline / rhythm 三项"只在一处执行"。Hub 在线时由 Hub 持有；Hub 失联超过租约时长，
 *   Edge 接管；Hub 恢复后下一次续约失败（被 Edge 占着）会主动让位，不会双方同时执行。
 *   租约表 executor_lease 本身在两核之间不复制（各端只信自己库里的记录 + 对端心跳）。
 */

export const LEASE_NAMES = ['steward', 'deadline', 'rhythm'] as const;
export type LeaseName = (typeof LEASE_NAMES)[number];

export interface ReplicationOptions {
  store: Store;
  logger: Logger;
  householdId: string;
  role: 'hub' | 'edge';
  peerUrl?: string;
  peerToken?: string;
  intervalMs: number;
  leaseMs: number;
  nodeId?: string;
  fetchImpl?: typeof fetch;
  now?: () => Date;
}

export interface ReplicationStatus {
  enabled: boolean;
  nodeId: string;
  role: 'hub' | 'edge';
  peerReachable: boolean | null;
  lastSyncAt: string | null;
  lastError: string | null;
  pushed: number;
  pulled: number;
  conflicts: number;
}

/** 对端最近一次回应的时刻（心跳）；超过租约时长视为失联。 */
export function peerIsAlive(lastSeenMs: number | null, nowMs: number, leaseMs: number): boolean {
  return lastSeenMs !== null && nowMs - lastSeenMs < leaseMs;
}

/**
 * 是否应该由本节点执行后台任务（纯函数，便于测试）。
 *   - Hub：对端没占着租约就执行；
 *   - Edge：对端（Hub）在线时让它执行，失联超过租约时长才接管。
 */
export function shouldExecuteHere(input: {
  role: 'hub' | 'edge';
  peerAlive: boolean;
  /** 本地租约记录：谁持有、何时过期 */
  lease: { holder: string; expiresAt: string } | undefined;
  nodeId: string;
  now: Date;
}): boolean {
  const { lease } = input;
  if (lease && Date.parse(lease.expiresAt) > input.now.getTime() && lease.holder !== input.nodeId)
    return false;
  if (input.role === 'hub') return true;
  return !input.peerAlive;
}

export class ReplicationService {
  private timer: NodeJS.Timeout | undefined;
  private busy = false;
  private peerSeenAt: number | null = null;
  private status: ReplicationStatus;

  constructor(private readonly o: ReplicationOptions) {
    const nodeId = enableReplication(o.store.db, o.nodeId);
    this.status = {
      enabled: true,
      nodeId,
      role: o.role,
      peerReachable: null,
      lastSyncAt: null,
      lastError: null,
      pushed: 0,
      pulled: 0,
      conflicts: 0,
    };
  }

  get nodeId(): string {
    return replicationNodeId(this.o.store.db);
  }

  getStatus(): ReplicationStatus {
    return { ...this.status };
  }

  recentConflicts(limit = 20) {
    return recentConflicts(this.o.store.db, limit);
  }

  start(): void {
    if (this.timer || !this.o.peerUrl) return;
    this.timer = setInterval(() => void this.syncOnce().catch(() => {}), this.o.intervalMs);
    this.timer.unref();
    void this.syncOnce().catch(() => {});
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
    this.timer = undefined;
  }

  // -------------------------------------------------------------------------
  // 作为被动端：对端来推 / 来拉
  // -------------------------------------------------------------------------

  /** 接收对端推来的操作（授权过滤：只认本家庭）。 */
  receive(ops: readonly ReplOp[]): { applied: number; skipped: number; rejected: number; conflicts: number } {
    this.markPeerSeen();
    const r = applyOps(this.o.store.db, ops, { householdId: this.o.householdId });
    this.status.pulled += r.applied;
    this.status.conflicts += r.conflicts.length;
    for (const c of r.conflicts.slice(0, 3)) {
      this.o.store.journal.add(
        { householdId: this.o.householdId, memberId: this.primaryMember() },
        {
          at: new Date(),
          actor: 'butler',
          kind: 'replication.conflict',
          summary: `两边同时改了「${c.tbl}」的 ${c.field}，保留了较新的`,
        },
      );
    }
    return { applied: r.applied, skipped: r.skipped, rejected: r.rejected, conflicts: r.conflicts.length };
  }

  /** 对端来拉：返回本节点自己产生的、游标之后的操作。 */
  serve(after: number, limit = 500): { ops: ReplOp[]; lastSeq: number; nodeId: string } {
    this.markPeerSeen();
    const { ops, lastSeq } = readLocalOps(this.o.store.db, after, limit);
    return { ops, lastSeq, nodeId: this.nodeId };
  }

  private markPeerSeen(): void {
    this.peerSeenAt = (this.o.now?.() ?? new Date()).getTime();
    this.status.peerReachable = true;
  }

  private primaryMember(): string {
    return this.o.store.households.listMembers(this.o.householdId)[0]?.id ?? '';
  }

  // -------------------------------------------------------------------------
  // 作为主动端：定时推拉
  // -------------------------------------------------------------------------

  async syncOnce(): Promise<void> {
    if (this.busy || !this.o.peerUrl) return;
    this.busy = true;
    const f = this.o.fetchImpl ?? fetch;
    const headers: Record<string, string> = { 'content-type': 'application/json' };
    if (this.o.peerToken) headers['authorization'] = `Bearer ${this.o.peerToken}`;
    const base = this.o.peerUrl.replace(/\/$/, '');
    const db = this.o.store.db;
    const peer = 'peer';
    try {
      // 推：追平为止（一次 500 条，最多 20 批，避免无限循环）
      for (let i = 0; i < 20; i++) {
        const cur = getCursor(db, peer, 'push');
        const { ops, lastSeq } = readLocalOps(db, cur, 500);
        if (ops.length === 0) break;
        const res = await f(`${base}/api/v1/repl/push`, {
          method: 'POST',
          headers,
          body: JSON.stringify({ nodeId: this.nodeId, ops }),
          signal: AbortSignal.timeout(20_000),
        });
        if (!res.ok) throw new Error(`推送失败 HTTP ${res.status}`);
        setCursor(db, peer, 'push', lastSeq);
        this.status.pushed += ops.length;
      }
      // 拉
      for (let i = 0; i < 20; i++) {
        const cur = getCursor(db, peer, 'pull');
        const res = await f(`${base}/api/v1/repl/pull?after=${cur}`, {
          headers,
          signal: AbortSignal.timeout(20_000),
        });
        if (!res.ok) throw new Error(`拉取失败 HTTP ${res.status}`);
        const body = (await res.json()) as { ops?: ReplOp[]; lastSeq?: number };
        const ops = body.ops ?? [];
        if (ops.length === 0) break;
        const r = this.receive(ops);
        setCursor(db, peer, 'pull', body.lastSeq ?? cur);
        if (r.applied === 0 && ops.length < 500) break;
      }
      this.markPeerSeen();
      this.status.lastSyncAt = new Date().toISOString();
      this.status.lastError = null;
      pruneOplog(db, 7);
    } catch (err) {
      this.status.peerReachable = false;
      this.status.lastError = errorMessage(err);
      this.o.logger.warn({ err: errorMessage(err) }, '两核复制：对端暂时连不上，稍后重试');
    } finally {
      this.busy = false;
    }
  }

  // -------------------------------------------------------------------------
  // 执行权租约
  // -------------------------------------------------------------------------

  /**
   * 这一项后台任务（steward / deadline / rhythm）现在是否该由本节点执行。
   * 返回 true 时顺便续约；调用方在每次 tick 前问一次即可。
   */
  mayExecute(name: LeaseName): boolean {
    const now = this.o.now?.() ?? new Date();
    const alive = peerIsAlive(this.peerSeenAt, now.getTime(), this.o.leaseMs);
    const lease = this.o.store.leases.get(name);
    const ok = shouldExecuteHere({ role: this.o.role, peerAlive: alive, lease, nodeId: this.nodeId, now });
    if (!ok) return false;
    return this.o.store.leases.acquire(name, this.nodeId, this.o.leaseMs, now);
  }

  /** 把对端告知的租约持有情况记到本地（对端续约时通过心跳带来）。 */
  noteRemoteLease(name: LeaseName, holder: string, expiresAt: string): void {
    this.o.store.db
      .prepare(
        `INSERT INTO executor_lease (name, holder, expires_at, updated_at) VALUES (?, ?, ?, ?)
         ON CONFLICT(name) DO UPDATE SET holder = excluded.holder, expires_at = excluded.expires_at, updated_at = excluded.updated_at
         WHERE executor_lease.holder != ? OR executor_lease.expires_at < excluded.expires_at`,
      )
      .run(name, holder, expiresAt, new Date().toISOString(), this.nodeId);
  }
}
