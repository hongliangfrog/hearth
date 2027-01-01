/*
 * 懂我的管家的调度（需求 26、28、29）：在调度循环里按时机唤醒
 *   - 主动发现：事件触发（防抖 2 分钟）+ 每日巡检（默认 04:00，模型巡检）；
 *   - 复盘：日终（21:30）、每周（周日 20:30）、每月（1 日 09:00）、事务结案即复盘；
 *   - 用户模型推断：每日一次（巡检之后）。
 * 所有产出只“提出”，不执行写操作；推送统一走 deliver（遵守推送预算由调用方负责）。
 */
import type { Logger } from '@hearth/core';
import { errorMessage } from '@hearth/core';
import { Discovery, Reviewer, TraitMiner } from '@hearth/butler';
import type { Complete } from '@hearth/butler';
import type { Insight, Matter, Review, Scope, Store } from '@hearth/store';

export interface MindSchedule {
  patrolAt: string;
  dailyAt: string;
  weeklyAt: string;
  weeklyDay: number;
  monthlyAt: string;
}

export const DEFAULT_MIND_SCHEDULE: MindSchedule = {
  patrolAt: '04:00',
  dailyAt: '21:30',
  weeklyAt: '20:30',
  weeklyDay: 0,
  monthlyAt: '09:00',
};

export interface MindServiceDeps {
  store: Store;
  logger: Logger;
  timezone: string;
  /** 思考档模型；未配置时只跑确定性部分（检测器 + 模板复盘） */
  think?: Complete;
  deliverInsight: (scope: Scope, insight: Insight) => void;
  deliverReview: (scope: Scope, review: Review) => void;
  budgets?: (scope: Scope) => Array<{ category: string; monthlyAmount: number; spent: number; forecast: number }>;
  schedule?: Partial<MindSchedule>;
  now?: () => Date;
}

export class MindService {
  readonly discovery: Discovery;
  readonly reviewer: Reviewer;
  private readonly miner: TraitMiner | undefined;
  private readonly schedule: MindSchedule;
  /** scopeKey → 上次跑某项的本地日期（每天一次） */
  private readonly ran = new Map<string, string>();
  private readonly dirty = new Map<string, number>();
  private busy = false;

  constructor(private readonly deps: MindServiceDeps) {
    this.schedule = { ...DEFAULT_MIND_SCHEDULE, ...deps.schedule };
    this.discovery = new Discovery({
      store: deps.store,
      timezone: deps.timezone,
      complete: deps.think,
      deliver: deps.deliverInsight,
      budgets: deps.budgets,
      now: deps.now,
    });
    this.reviewer = new Reviewer({
      store: deps.store,
      timezone: deps.timezone,
      complete: deps.think,
      deliver: deps.deliverReview,
      now: deps.now,
    });
    this.miner = deps.think
      ? new TraitMiner({ store: deps.store, timezone: deps.timezone, complete: deps.think, now: deps.now })
      : undefined;
  }

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 有新信号 / 截图 / 事务 / 日程变化：2 分钟后跑一次检测器。 */
  touch(scope: Scope): void {
    const key = `${scope.householdId}:${scope.memberId}`;
    if (!this.dirty.has(key)) this.dirty.set(key, this.now().getTime() + 120_000);
  }

  /** 事务结案：写复盘（后台）。 */
  onMatterClosed(scope: Scope, matter: Matter): void {
    void this.reviewer
      .matter(scope, matter, AbortSignal.timeout(120_000))
      .catch((err: unknown) => this.deps.logger.warn({ err: errorMessage(err) }, '事务复盘失败'));
  }

  /** 调度循环每轮调用。 */
  async tick(scopes: Scope[]): Promise<void> {
    if (this.busy) return;
    this.busy = true;
    try {
      const now = this.now();
      const local = localParts(now, this.deps.timezone);
      for (const scope of scopes) {
        const key = `${scope.householdId}:${scope.memberId}`;
        // 事件触发的检测
        const due = this.dirty.get(key);
        if (due !== undefined && due <= now.getTime()) {
          this.dirty.delete(key);
          this.safe('detect', () => this.discovery.detect(scope));
        }
        // 每日巡检：检测器 + 模型巡检 + 用户模型推断
        if (this.once(key, 'patrol', local, this.schedule.patrolAt)) {
          this.safe('detect', () => this.discovery.detect(scope));
          this.discovery.housekeeping();
          await this.safeAsync('patrol', () => this.discovery.patrol(scope, AbortSignal.timeout(300_000)));
          const miner = this.miner;
          if (miner)
            await this.safeAsync('traits', () => miner.mine(scope, AbortSignal.timeout(300_000)));
          this.deps.store.idempotency.purgeOlderThan(7, now);
        }
        if (this.once(key, 'daily', local, this.schedule.dailyAt))
          await this.safeAsync('daily', () => this.reviewer.periodic(scope, 'daily', AbortSignal.timeout(180_000)));
        if (local.weekday === this.schedule.weeklyDay && this.once(key, 'weekly', local, this.schedule.weeklyAt))
          await this.safeAsync('weekly', () => this.reviewer.periodic(scope, 'weekly', AbortSignal.timeout(300_000)));
        if (local.day === 1 && this.once(key, 'monthly', local, this.schedule.monthlyAt))
          await this.safeAsync('monthly', () => this.reviewer.periodic(scope, 'monthly', AbortSignal.timeout(300_000)));
      }
    } finally {
      this.busy = false;
    }
  }

  /** 到点且今天还没跑过：返回 true 并记下。 */
  private once(key: string, what: string, local: LocalParts, at: string): boolean {
    const [h = 0, m = 0] = at.split(':').map(Number);
    if (local.hour * 60 + local.minute < h * 60 + m) return false;
    const k = `${key}:${what}`;
    if (this.ran.get(k) === local.date) return false;
    this.ran.set(k, local.date);
    return true;
  }

  private safe(what: string, fn: () => unknown): void {
    try {
      fn();
    } catch (err) {
      this.deps.logger.warn({ what, err: errorMessage(err) }, '管家思考任务失败');
    }
  }

  private async safeAsync(what: string, fn: () => Promise<unknown>): Promise<void> {
    try {
      await fn();
    } catch (err) {
      this.deps.logger.warn({ what, err: errorMessage(err) }, '管家思考任务失败');
    }
  }
}

interface LocalParts {
  date: string;
  hour: number;
  minute: number;
  weekday: number;
  day: number;
}

function localParts(d: Date, timeZone: string): LocalParts {
  const f = new Intl.DateTimeFormat('en-CA', {
    timeZone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    weekday: 'short',
    hourCycle: 'h23',
  });
  const p = Object.fromEntries(f.formatToParts(d).map((x) => [x.type, x.value]));
  const weekdays = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
  return {
    date: `${p['year']}-${p['month']}-${p['day']}`,
    hour: Number(p['hour']),
    minute: Number(p['minute']),
    weekday: weekdays.indexOf(p['weekday'] ?? 'Sun'),
    day: Number(p['day']),
  };
}
