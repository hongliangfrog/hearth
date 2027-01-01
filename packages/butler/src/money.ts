import { formatLocal, fromLocalParts, localDayRange, toLocalParts } from '@hearth/core';
import type { NudgeInput, Scope, Store } from '@hearth/store';
import { TOTAL_BUDGET } from '@hearth/store';
import { Action } from './actions.js';

/*
 * 预算与预测、订阅清理（docs/CAPABILITY_GAPS.md 6，目标 money.budget / money.subscriptions）。
 * 全部为确定性计算：模型只在“问问管家”时参与解释。
 */

const DAY = 86_400_000;
const yuan = (n: number) => `¥${Math.round(n).toLocaleString('zh-CN')}`;

export interface BudgetStatus {
  category: string;
  monthlyAmount: number;
  spent: number;
  /** 按本月已过天数线性预测的月底支出 */
  forecast: number;
  /** spent / monthlyAmount */
  ratio: number;
  state: 'ok' | 'warning' | 'over';
}

export interface MonthProgress {
  monthStart: Date;
  monthEnd: Date;
  /** 本月已过的比例（0~1） */
  elapsed: number;
  daysLeft: number;
}

export function monthProgress(now: Date, tz: string): MonthProgress {
  const p = toLocalParts(now, tz);
  const monthStart = fromLocalParts(
    { year: p.year, month: p.month, day: 1, hour: 0, minute: 0, second: 0 },
    tz,
  );
  const monthEnd = fromLocalParts(
    { year: p.year, month: p.month + 1, day: 1, hour: 0, minute: 0, second: 0 },
    tz,
  );
  const total = monthEnd.getTime() - monthStart.getTime();
  const passed = now.getTime() - monthStart.getTime();
  return {
    monthStart,
    monthEnd,
    elapsed: Math.min(1, Math.max(0.03, passed / total)),
    daysLeft: Math.max(0, Math.ceil((monthEnd.getTime() - now.getTime()) / DAY)),
  };
}

/** 本月各预算的执行情况与月底预测。 */
export function budgetStatus(
  store: Store,
  scope: Scope,
  tz: string,
  now = new Date(),
): BudgetStatus[] {
  const budgets = store.budgets.list(scope);
  if (budgets.length === 0) return [];
  const mp = monthProgress(now, tz);
  const s = store.finance.summary(scope, mp.monthStart, localDayRange(now, tz).end);
  const byCat = new Map(s.byCategory.map((c) => [c.category, c.amount]));
  return budgets.map((b) => {
    const spent = b.category === TOTAL_BUDGET ? s.totalOut : (byCat.get(b.category) ?? 0);
    // 前 5 天数据太少，预测按“已花 + 剩余天数 × 预算日均”保守估计
    const forecast =
      mp.elapsed < 0.17 ? spent + (b.monthlyAmount / 30) * mp.daysLeft : spent / mp.elapsed;
    const ratio = spent / b.monthlyAmount;
    return {
      category: b.category,
      monthlyAmount: b.monthlyAmount,
      spent: Math.round(spent * 100) / 100,
      forecast: Math.round(forecast * 100) / 100,
      ratio: Math.round(ratio * 100) / 100,
      state:
        spent > b.monthlyAmount ? 'over' : forecast > b.monthlyAmount * 1.05 ? 'warning' : 'ok',
    };
  });
}

/**
 * 预算与订阅的主动提醒（调度器每轮调用，按 dedupeKey 去重）：
 * - 某预算预计超支：每月每类最多提醒两次（预计超支 / 已超支）；
 * - 订阅清单：每月 1 日进简报，列出周期性扣费，问还用不用。
 */
export class MoneyWatcher {
  constructor(
    private readonly deps: {
      store: Store;
      now?: () => Date;
      goalFor?: (id: string) => string | undefined;
    },
    private readonly tz: string,
  ) {}

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  tick(scope: Scope): number {
    return this.budgets(scope) + this.subscriptions(scope);
  }

  budgets(scope: Scope): number {
    const now = this.now();
    const month = formatLocal(now, this.tz).slice(0, 7);
    let n = 0;
    for (const b of budgetStatus(this.deps.store, scope, this.tz, now)) {
      if (b.state === 'ok') continue;
      const label = b.category === TOTAL_BUDGET ? '本月总支出' : `本月${b.category}`;
      const created = this.emit(scope, {
        matterId: null,
        goalId: this.deps.goalFor?.('money.budget'),
        dedupeKey: `budget.${b.state}:${b.category}:${month}`,
        category: `budget.${b.state}`,
        tier: b.state === 'over' ? 'now' : 'digest',
        title: b.state === 'over' ? `${label}已超预算` : `${label}可能会超预算`,
        body:
          b.state === 'over'
            ? `已花 ${yuan(b.spent)}，预算 ${yuan(b.monthlyAmount)}`
            : `已花 ${yuan(b.spent)}（预算 ${yuan(b.monthlyAmount)}），照这个速度月底约 ${yuan(b.forecast)}`,
        actions: [
          Action.ask(
            '看看怎么省',
            `${label}预算 ${yuan(b.monthlyAmount)}，已经花了 ${yuan(b.spent)}，月底预计 ${yuan(b.forecast)}。帮我看看主要花在哪、剩下的日子怎么安排`,
          ),
        ],
        notBefore: now,
        expiresAt: new Date(now.getTime() + 5 * DAY),
        attempt: 1,
      });
      if (created) {
        n++;
        this.deps.store.journal.add(scope, {
          kind: 'insight',
          summary: `${label}：已花 ${yuan(b.spent)}，预算 ${yuan(b.monthlyAmount)}`,
          at: now,
        });
      }
    }
    return n;
  }

  /** 每月 1~3 日生成一次订阅清单（进简报，不推送）。 */
  subscriptions(scope: Scope): number {
    const now = this.now();
    const p = toLocalParts(now, this.tz);
    if (p.day > 3) return 0;
    const list = this.deps.store.finance.recurring(scope, now);
    if (list.length === 0) return 0;
    const total = list.reduce((s, x) => s + x.amount, 0);
    const lines = list.slice(0, 6).map((x) => `${x.merchant} ${yuan(x.amount)}/月`);
    const created = this.emit(scope, {
      matterId: null,
      goalId: this.deps.goalFor?.('money.subscriptions'),
      dedupeKey: `subscriptions:${formatLocal(now, this.tz).slice(0, 7)}`,
      category: 'money.subscriptions',
      tier: 'digest',
      title: `每月固定扣费 ${list.length} 项，约 ${yuan(total)}`,
      body: lines.join('、') + (list.length > 6 ? ' 等' : ''),
      actions: [
        Action.ask(
          '哪些可以取消',
          `这些是我每月固定的扣费：${lines.join('；')}。帮我判断哪些可能已经不用了，怎么取消`,
        ),
      ],
      notBefore: now,
      expiresAt: new Date(now.getTime() + 7 * DAY),
      attempt: 1,
    });
    return created ? 1 : 0;
  }

  private emit(scope: Scope, input: NudgeInput): boolean {
    if (this.deps.store.feedback.mutedCategories(scope).includes(input.category)) return false;
    return this.deps.store.nudges.create(scope, input) !== undefined;
  }
}
