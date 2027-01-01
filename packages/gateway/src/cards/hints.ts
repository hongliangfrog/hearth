import { toLocalParts } from '@hearth/core';
import type { Scope, Store } from '@hearth/store';

/*
 * R06 M4 简报预筛线索（SPEC §5.2、§10.5）。
 *
 * Hearth 用规则先算出「今天可能值得说的」几条硬线索，追加进 brief 任务的 prompt，
 * 帮弱引擎少漏、少编。这里只做「该不该提」的粗筛与取数，结论由引擎写。
 *
 * 只调用 store 里真实存在的方法：reminders.list / finance.summary / budgets.list / calendar.list。
 * 每类最多 3 条；某类没有数据就不产出，绝不塞占位。
 */

const DAY = 24 * 60 * 60 * 1000;

/** dueAt（ISO 串）按家庭时区写成 `M/D`。 */
function md(iso: string, tz: string): string {
  const p = toLocalParts(new Date(iso), tz);
  return `${String(p.month)}/${String(p.day)}`;
}

/** 未来 31 天里最近的截止（提醒），最多 3 条。 */
function windowHints(store: Store, scope: Scope, now: Date, tz: string): string[] {
  const soon = store.reminders
    .list(scope, { status: 'active', from: now, to: new Date(now.getTime() + 31 * DAY), limit: 3 })
    .map((r) => `${r.title} ${md(r.dueAt, tz)}`);
  return soon.length >= 2 ? [`时间窗口：${soon.join('；')}`] : [];
}

/** 近 30 天支出对预算：总览一条 + 用到 ≥80% 的类别最多 2 条。 */
function moneyHints(store: Store, scope: Scope, now: Date): string[] {
  const out: string[] = [];
  const spend = store.finance.summary(scope, new Date(now.getTime() - 30 * DAY), now);
  if (spend.totalOut > 0) out.push(`钱：近 30 天已支出 ¥${spend.totalOut.toFixed(0)}`);
  const budgets = new Map(store.budgets.list(scope).map((b) => [b.category, b.monthlyAmount]));
  const hot = spend.byCategory
    .map((c) => {
      const cap = budgets.get(c.category);
      return cap && cap > 0 ? { category: c.category, pct: Math.round((c.amount / cap) * 100) } : null;
    })
    .filter((x): x is { category: string; pct: number } => x !== null && x.pct >= 80)
    .sort((a, b) => b.pct - a.pct)
    .slice(0, 2);
  for (const h of hot) out.push(`钱：${h.category}已用预算 ${h.pct}%`);
  return out;
}

/** 未来 7 天的日历事件，最多 3 条。 */
function familyHints(store: Store, scope: Scope, now: Date, tz: string): string[] {
  const evs = store.calendar
    .list(scope, now, new Date(now.getTime() + 7 * DAY))
    .slice(0, 3)
    .map((e) => `${e.title} ${md(e.startAt, tz)}`);
  return evs.length > 0 ? [`家人与日程：${evs.join('；')}`] : [];
}

/**
 * 汇总本次简报的预筛线索（SPEC §10.5）。每类最多 3 条，无数据的类不产出；
 * 全都没有时返回空数组，引擎据此判断「今天很干净」只出一张状态卡。
 */
export function briefHints(store: Store, scope: Scope, now: Date, tz: string): string[] {
  return [...windowHints(store, scope, now, tz), ...moneyHints(store, scope, now), ...familyHints(store, scope, now, tz)];
}
