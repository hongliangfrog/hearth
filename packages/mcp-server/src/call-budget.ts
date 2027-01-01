/*
 * 工具调用次数上限（需求 7.5）：单轮最多 12 次；后台任务单步最多 30 次。
 * 超限后不再执行工具，返回"已暂停，请示主人"，由调用方（引擎 / 任务）把情况告诉主人。
 * 纯逻辑，便于测试；接入点在 ToolExecutor（按 turn 计数）与 NativeEngine（兜底）。
 */

export const TURN_CALL_LIMIT = 12;
export const BACKGROUND_STEP_CALL_LIMIT = 30;

export type BudgetKind = 'turn' | 'background';

export class CallBudget {
  private readonly counts = new Map<string, { n: number; at: number }>();

  constructor(
    private readonly limits: { turn: number; background: number } = {
      turn: TURN_CALL_LIMIT,
      background: BACKGROUND_STEP_CALL_LIMIT,
    },
    private readonly ttlMs = 60 * 60_000,
  ) {}

  /** 记一次调用。返回是否仍在额度内（超限时不计数，保持"暂停"状态直到主人放行）。 */
  take(key: string, kind: BudgetKind, now = Date.now()): { ok: boolean; used: number; limit: number } {
    this.sweep(now);
    const limit = kind === 'turn' ? this.limits.turn : this.limits.background;
    const cur = this.counts.get(key) ?? { n: 0, at: now };
    if (cur.n >= limit) return { ok: false, used: cur.n, limit };
    cur.n += 1;
    cur.at = now;
    this.counts.set(key, cur);
    return { ok: true, used: cur.n, limit };
  }

  /** 主人放行：清零该键，之后可以继续。 */
  reset(key: string): void {
    this.counts.delete(key);
  }

  used(key: string): number {
    return this.counts.get(key)?.n ?? 0;
  }

  private sweep(now: number): void {
    if (this.counts.size < 256) return;
    for (const [k, v] of this.counts) if (now - v.at > this.ttlMs) this.counts.delete(k);
  }
}

/** 一轮对话的计数键：会话 + 轮次戳。 */
export const turnKey = (conversationId: string | undefined, turnStamp: string | undefined): string =>
  `${conversationId ?? 'none'}:${turnStamp ?? 'na'}`;

/** 超限时返回给模型的话。 */
export function overLimitText(kind: BudgetKind, limit: number): string {
  return kind === 'turn'
    ? `这一轮已经调用了 ${limit} 次工具，先暂停。请用一两句话告诉主人：已经做了什么、还差什么，并问他是否继续。不要再调用工具。`
    : `这一步已经调用了 ${limit} 次工具，任务先暂停。请把进展和还差的部分写清楚，交给主人决定是否继续。`;
}
