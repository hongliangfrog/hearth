import { localDayRange } from '@hearth/core';
import type { NudgeInput, Scope, Store, Txn } from '@hearth/store';
import { Action } from './actions.js';

/*
 * 洞察引擎（docs/BUTLER_UPGRADE.md 3.4）：跨多条信号发现单条规则看不到的问题。
 * 全部为确定性规则：规则负责“发现”，“解释和建议”交给智能体（推送带“问问管家”动作）。
 * 生成的推送用 dedupeKey 去重，同一个发现只说一次。
 */

const MIN = 60_000;
const DAY = 86_400_000;

export interface InsightOptions {
  timezone: string;
  /** 疑似重复扣款的时间窗口 */
  duplicateWindowMs: number;
  /** 类别支出异常：本周 ≥ 过去 4 周周均值的倍数 */
  spikeRatio: number;
  /** 类别支出异常：至少多出的金额（元），避免小额类别误报 */
  spikeMinDelta: number;
}

export const DEFAULT_INSIGHTS: Omit<InsightOptions, 'timezone'> = {
  duplicateWindowMs: 10 * MIN,
  spikeRatio: 1.8,
  spikeMinDelta: 200,
};

const yuan = (n: number) =>
  `¥${n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;

export class InsightEngine {
  private readonly opts: InsightOptions;

  constructor(
    private readonly deps: {
      store: Store;
      now?: () => Date;
      goalFor?: (topic: string) => string | undefined;
    },
    options: Partial<InsightOptions> & { timezone: string },
  ) {
    this.opts = { ...DEFAULT_INSIGHTS, ...options };
  }

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 新记一笔支出后检查：疑似重复扣款。返回生成的洞察数。 */
  onTxn(scope: Scope, txn: Txn): number {
    if (txn.direction !== 'out' || !txn.merchant) return 0;
    const dupes = this.deps.store.finance.similar(scope, {
      merchant: txn.merchant,
      amount: txn.amount,
      around: new Date(txn.occurredAt),
      windowMs: this.opts.duplicateWindowMs,
      excludeId: txn.id,
    });
    if (dupes.length === 0) return 0;
    const now = this.now();
    // 按“商户 + 金额 + 较早那笔”去重：三连扣也只提醒一次
    const first =
      [...dupes, txn].sort((a, b) => a.occurredAt.localeCompare(b.occurredAt))[0] ?? txn;
    const created = this.emit(scope, {
      matterId: null,
      goalId: this.deps.goalFor?.('money.anomaly'),
      dedupeKey: `insight.duplicate:${first.id}`,
      category: 'insight.duplicate_charge',
      tier: 'now',
      title: `疑似重复扣款：${txn.merchant}`,
      body: `${yuan(txn.amount)} 在 ${Math.round(this.opts.duplicateWindowMs / MIN)} 分钟内扣了 ${dupes.length + 1} 次，确认一下是不是重复支付`,
      actions: [
        Action.ask(
          '帮我看看',
          `${txn.merchant} 在短时间内扣了 ${dupes.length + 1} 次 ${yuan(txn.amount)}，帮我判断是不是重复扣款，以及怎么申请退款`,
        ),
      ],
      notBefore: now,
      expiresAt: new Date(now.getTime() + 3 * DAY),
      attempt: 1,
    });
    if (created) {
      this.deps.store.journal.add(scope, {
        at: this.now(),
        kind: 'insight',
        summary: `发现 ${txn.merchant} 疑似重复扣款 ${yuan(txn.amount)}`,
        goalId: this.deps.goalFor?.('money.anomaly'),
      });
    }
    return created ? 1 : 0;
  }

  /**
   * 类别支出异常升高：本周（近 7 天）某类别 ≥ 过去 4 周该类别周均值 × 倍数，且多出不少于阈值。
   * 每周每个类别最多提醒一次（dedupeKey 含本周起始日）。
   */
  scanSpending(scope: Scope): number {
    const now = this.now();
    const todayEnd = localDayRange(now, this.opts.timezone).end;
    const weekStart = new Date(localDayRange(now, this.opts.timezone).start.getTime() - 6 * DAY);
    const week = this.deps.store.finance.summary(scope, weekStart, todayEnd);
    if (week.totalOut === 0) return 0;
    const past = this.deps.store.finance.summary(
      scope,
      new Date(weekStart.getTime() - 28 * DAY),
      weekStart,
    );
    const pastBy = new Map(past.byCategory.map((c) => [c.category, c.amount / 4]));
    let n = 0;
    for (const c of week.byCategory) {
      const avg = pastBy.get(c.category) ?? 0;
      // 过去没有该类别的数据时无从比较（新类别不报）
      if (avg <= 0) continue;
      if (c.amount < avg * this.opts.spikeRatio || c.amount - avg < this.opts.spikeMinDelta)
        continue;
      const ratio = Math.round((c.amount / avg) * 10) / 10;
      const created = this.emit(scope, {
        matterId: null,
        goalId: this.deps.goalFor?.('money.tracking'),
        dedupeKey: `insight.spike:${c.category}:${weekStart.toISOString().slice(0, 10)}`,
        category: 'insight.spending_spike',
        tier: 'digest',
        title: `${c.category}这周花得比平时多`,
        body: `近 7 天 ${yuan(c.amount)}，是过去 4 周平均的 ${ratio} 倍`,
        actions: [
          Action.ask(
            '看看花在哪',
            `我这周${c.category}花了 ${yuan(c.amount)}，平时一周大约 ${yuan(avg)}。帮我看看主要花在哪里，有没有可以省的`,
          ),
        ],
        notBefore: now,
        expiresAt: new Date(now.getTime() + 3 * DAY),
        attempt: 1,
      });
      if (created) {
        n++;
        this.deps.store.journal.add(scope, {
          at: this.now(),
          kind: 'insight',
          summary: `${c.category}近 7 天 ${yuan(c.amount)}，约为平时的 ${ratio} 倍`,
          goalId: this.deps.goalFor?.('money.tracking'),
        });
      }
    }
    return n;
  }

  private emit(scope: Scope, input: NudgeInput): boolean {
    if (this.deps.store.feedback.mutedCategories(scope).includes(input.category)) return false;
    return this.deps.store.nudges.create(scope, input) !== undefined;
  }
}
