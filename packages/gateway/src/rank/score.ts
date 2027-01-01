import type { Suggestion, SuggestionChannel } from '@hearth/store';

/*
 * 统一排序（EVOLUTION_DESIGN §4.5）。全部是纯函数。
 *   urgency = due_at 为空 ? 0.3 : clamp(1 - 距离截止的小时数 / 168, 0.1, 1)
 *   score   = loss/5 × urgency × confidence ÷ interrupt × weight
 */
export const DEFAULT_BUDGET = { push: 5, today: 3, pushThreshold: 0.5, briefThreshold: 0.1 } as const;

export interface Budget {
  push: number;
  today: number;
  pushThreshold: number;
  briefThreshold: number;
}

export function urgencyOf(dueAt: string | null, now: Date): number {
  if (!dueAt) return 0.3;
  const hours = (Date.parse(dueAt) - now.getTime()) / 3_600_000;
  if (Number.isNaN(hours)) return 0.3;
  return Math.min(1, Math.max(0.1, 1 - hours / 168));
}

export function scoreOf(
  s: Pick<Suggestion, 'loss' | 'dueAt' | 'confidence' | 'interrupt'>,
  weight: number,
  now: Date,
): number {
  const interrupt = Math.max(1, s.interrupt);
  return Math.round(((s.loss / 5) * urgencyOf(s.dueAt, now) * s.confidence * weight / interrupt) * 10000) / 10000;
}

export interface Ranked {
  id: string;
  score: number;
  mustPush: boolean;
  dueAt: string | null;
}

/**
 * 分配渠道：
 * - mustPush（截止当天 / 前一天）永远 push，不受预算限制，也不占用预算；
 * - 其余 score ≥ pushThreshold 且预算未满 → push；
 * - 否则按分数取前 today 条 → today；
 * - 其余 score ≥ briefThreshold → brief；再低 → hold。
 * 输入已按 score 降序；pushedToday 为当天已占用的推送预算。
 */
export function assignChannels(
  ranked: Ranked[],
  budget: Budget,
  pushedToday: number,
): Map<string, SuggestionChannel> {
  const out = new Map<string, SuggestionChannel>();
  let pushLeft = Math.max(0, budget.push - pushedToday);
  let todayLeft = budget.today;
  for (const r of [...ranked].sort((a, b) => b.score - a.score)) {
    if (r.mustPush) {
      out.set(r.id, 'push');
      continue;
    }
    if (r.score >= budget.pushThreshold && pushLeft > 0) {
      out.set(r.id, 'push');
      pushLeft--;
    } else if (r.score >= budget.briefThreshold && todayLeft > 0) {
      out.set(r.id, 'today');
      todayLeft--;
    } else if (r.score >= budget.briefThreshold) {
      out.set(r.id, 'brief');
    } else {
      out.set(r.id, 'hold');
    }
  }
  return out;
}

/** 反馈对权重的调整。 */
export function nextWeight(current: number, feedback: 'useful' | 'useless' | 'mute'): number {
  const w = feedback === 'useful' ? current * 1.1 : feedback === 'useless' ? current * 0.8 : 0.2;
  return Math.min(2, Math.max(0.2, Math.round(w * 1000) / 1000));
}

/** 截止类 loss：金额 ≥ 1000 元为 4，否则 3；证件为 4。 */
export function lossForDeadline(kind: string, amountYuan?: number | null): number {
  if (kind === 'asset_doc' || kind === 'doc') return 4;
  return amountYuan !== undefined && amountYuan !== null && amountYuan >= 1000 ? 4 : 3;
}
