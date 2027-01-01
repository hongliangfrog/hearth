import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';

export interface AuditEntry {
  householdId: string;
  memberId?: string | null;
  actor: string;
  action: string;
  decision?: string;
  target?: string;
  sensitivity?: string;
  zone?: string;
  provider?: string;
  model?: string;
  tokensIn?: number;
  tokensOut?: number;
  durationMs?: number;
  /** 附加信息。不得包含对话内容、密钥或令牌。 */
  detail?: Record<string, unknown>;
}

export interface AuditRecord extends AuditEntry {
  id: string;
  ts: string;
}

interface AuditRow {
  id: string;
  ts: string;
  household_id: string;
  member_id: string | null;
  actor: string;
  action: string;
  decision: string | null;
  target: string | null;
  sensitivity: string | null;
  zone: string | null;
  provider: string | null;
  model: string | null;
  tokens_in: number | null;
  tokens_out: number | null;
  duration_ms: number | null;
  detail_json: string | null;
}

const opt = <T>(v: T | null): T | undefined => (v === null ? undefined : v);

export class AuditRepo {
  constructor(private readonly db: Db) {}

  write(entry: AuditEntry): void {
    this.db
      .prepare(
        `INSERT INTO audit (id, ts, household_id, member_id, actor, action, decision, target, sensitivity, zone, provider, model, tokens_in, tokens_out, duration_ms, detail_json)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        newId('aud'),
        nowIso(),
        entry.householdId,
        entry.memberId ?? null,
        entry.actor,
        entry.action,
        entry.decision ?? null,
        entry.target ?? null,
        entry.sensitivity ?? null,
        entry.zone ?? null,
        entry.provider ?? null,
        entry.model ?? null,
        entry.tokensIn ?? null,
        entry.tokensOut ?? null,
        entry.durationMs ?? null,
        entry.detail ? JSON.stringify(entry.detail) : null,
      );
  }

  list(
    householdId: string,
    filter: { action?: string; zone?: string; since?: string; limit?: number } = {},
  ): AuditRecord[] {
    const where = ['household_id = @householdId'];
    const params: Record<string, unknown> = {
      householdId,
      limit: Math.min(filter.limit ?? 100, 1000),
    };
    if (filter.action) {
      where.push('action LIKE @action');
      params['action'] = `${filter.action}%`;
    }
    if (filter.zone) {
      where.push('zone = @zone');
      params['zone'] = filter.zone;
    }
    if (filter.since) {
      where.push('ts >= @since');
      params['since'] = filter.since;
    }
    return this.db
      .prepare<Record<string, unknown>, AuditRow>(
        `SELECT * FROM audit WHERE ${where.join(' AND ')} ORDER BY ts DESC LIMIT @limit`,
      )
      .all(params)
      .map((r) => ({
        id: r.id,
        ts: r.ts,
        householdId: r.household_id,
        memberId: r.member_id,
        actor: r.actor,
        action: r.action,
        decision: opt(r.decision),
        target: opt(r.target),
        sensitivity: opt(r.sensitivity),
        zone: opt(r.zone),
        provider: opt(r.provider),
        model: opt(r.model),
        tokensIn: opt(r.tokens_in),
        tokensOut: opt(r.tokens_out),
        durationMs: opt(r.duration_ms),
        detail: r.detail_json ? (JSON.parse(r.detail_json) as Record<string, unknown>) : undefined,
      }));
  }

  /**
   * 模型用量（docs/ENTERPRISE_ROUNDS.md R2.1）：since 之后的模型调用，按用途与信任区汇总。
   * 用途取自调用者：engine:<id> 的 id（butler 对话、butler-think 管家工作 / 任务、vision 看图、title 起标题……），
   * 主人直接调用（member:）记为 direct。
   */
  usage(
    householdId: string,
    since: Date,
  ): {
    calls: number;
    tokens: number;
    cloudCalls: number;
    byPurpose: Array<{ purpose: string; calls: number; tokens: number }>;
  } {
    const rows = this.db
      .prepare<
        [string, string],
        { actor: string; zone: string | null; n: number; tokens: number | null }
      >(
        `SELECT actor, zone, COUNT(*) AS n, SUM(COALESCE(tokens_in,0) + COALESCE(tokens_out,0)) AS tokens
         FROM audit WHERE household_id = ? AND action IN ('llm.request', 'llm.embedding') AND ts >= ? AND decision = 'ok'
         GROUP BY actor, zone`,
      )
      .all(householdId, since.toISOString());
    const by = new Map<string, { calls: number; tokens: number }>();
    let calls = 0;
    let tokens = 0;
    let cloudCalls = 0;
    for (const r of rows) {
      const purpose = r.actor.startsWith('engine:') ? r.actor.slice(7) : 'direct';
      const cur = by.get(purpose) ?? { calls: 0, tokens: 0 };
      cur.calls += r.n;
      cur.tokens += r.tokens ?? 0;
      by.set(purpose, cur);
      calls += r.n;
      tokens += r.tokens ?? 0;
      if (r.zone === 'cloud' || r.zone === 'self_remote') cloudCalls += r.n;
    }
    return {
      calls,
      tokens,
      cloudCalls,
      byPurpose: [...by]
        .map(([purpose, v]) => ({ purpose, ...v }))
        .sort((a, b) => b.tokens - a.tokens),
    };
  }

  /** 某来源自某时刻起消耗的 token 总数（用于月度预算）。 */
  tokensUsedSince(provider: string, since: Date): number {
    const row = this.db
      .prepare<
        [string, string],
        { total: number | null }
      >("SELECT SUM(COALESCE(tokens_in,0) + COALESCE(tokens_out,0)) AS total FROM audit WHERE provider = ? AND action = 'llm.request' AND ts >= ?")
      .get(provider, since.toISOString());
    return row?.total ?? 0;
  }

  /**
   * 手机直连云端的 token 用量（docs/shengji/UPGRADE_REQUIREMENTS.md C-5）：
   * 手机经 POST /api/v1/usage/device 上报的记录，actor 形如 device:<tokenId>。
   * 直连不经过模型网关，预算按“所有设备合计”算，与供应商无关。
   */
  deviceTokensUsed(householdId: string, since: Date): number {
    const row = this.db
      .prepare<
        [string, string],
        { total: number | null }
      >("SELECT SUM(COALESCE(tokens_in,0) + COALESCE(tokens_out,0)) AS total FROM audit WHERE household_id = ? AND actor LIKE 'device:%' AND action = 'llm.request' AND ts >= ?")
      .get(householdId, since.toISOString());
    return row?.total ?? 0;
  }
}
