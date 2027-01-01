import { formatLocal, fromLocalParts, localDayRange, toLocalParts } from '@hearth/core';
import type { NudgeTier, Scope, Store } from '@hearth/store';
import { describeCounts } from '@hearth/store';
import { Action } from './actions.js';
import { buildBriefing } from './briefing.js';

/*
 * 节奏引擎（docs/BUTLER_UPGRADE.md 3.2）：管家的日节奏与周节奏。
 * - 早安简报：今天要处理的事（没事就不打扰）；
 * - 晚间汇报：今天帮你做了什么 + 明天要注意的事；
 * - 周报：本周支出、完成的事、目标进展、下周到期。
 *
 * 由调度器每轮调用 tick()；到点后生成推送，dedupeKey 含日期，一天只生成一次。
 * 推送的投放（免打扰、每日上限）仍由主动引擎统一负责。
 */

export interface LocalTime {
  hour: number;
  minute: number;
}

export interface RhythmOptions {
  timezone: string;
  morning: LocalTime;
  evening: LocalTime;
  /** 周报：星期几（1 = 周一 … 7 = 周日）与时间 */
  weeklyDay: number;
  weekly: LocalTime;
}

export const DEFAULT_RHYTHM: Omit<RhythmOptions, 'timezone'> = {
  morning: { hour: 7, minute: 45 },
  evening: { hour: 21, minute: 0 },
  weeklyDay: 7,
  weekly: { hour: 20, minute: 0 },
};

/** 目标视角：周报需要重点目标（窄接口，不依赖 @hearth/goals）。 */
export interface RhythmGoals {
  focus(): Array<{ id: string; title: string }>;
}

const DAY = 86_400_000;
const yuan = (n: number) => `¥${n.toLocaleString('zh-CN', { maximumFractionDigits: 0 })}`;

export class RhythmPlanner {
  private readonly opts: RhythmOptions;

  constructor(
    private readonly deps: { store: Store; now?: () => Date; goals?: RhythmGoals },
    options: Partial<RhythmOptions> & { timezone: string },
  ) {
    this.opts = { ...DEFAULT_RHYTHM, ...options };
  }

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 为所有成员检查节奏点。返回生成的推送数。 */
  tick(scopes: Scope[]): number {
    let n = 0;
    for (const scope of scopes) {
      if (this.due(this.opts.morning)) n += this.morning(scope) ? 1 : 0;
      if (this.due(this.opts.evening)) n += this.evening(scope) ? 1 : 0;
      if (this.isWeeklyDay() && this.due(this.opts.weekly)) n += this.weekly(scope) ? 1 : 0;
    }
    return n;
  }

  /** 当前时间是否已过某个本地时刻（同一天内；3 小时内有效，避免深夜补发早安）。 */
  private due(t: LocalTime): boolean {
    const now = this.now();
    const at = this.todayAt(t);
    return now.getTime() >= at.getTime() && now.getTime() - at.getTime() < 3 * 3_600_000;
  }

  private isWeeklyDay(): boolean {
    const p = toLocalParts(this.now(), this.opts.timezone);
    // 用 UTC 构造同一日历日，取星期（0 = 周日）
    const dow = new Date(Date.UTC(p.year, p.month - 1, p.day)).getUTCDay();
    return (dow === 0 ? 7 : dow) === this.opts.weeklyDay;
  }

  private todayAt(t: LocalTime): Date {
    const p = toLocalParts(this.now(), this.opts.timezone);
    return fromLocalParts({ ...p, hour: t.hour, minute: t.minute, second: 0 }, this.opts.timezone);
  }

  private dayKey(): string {
    return formatLocal(this.now(), this.opts.timezone).slice(0, 10);
  }

  private create(
    scope: Scope,
    kind: 'morning' | 'evening' | 'weekly',
    tier: NudgeTier,
    title: string,
    body: string,
    prompt: string,
  ): boolean {
    const category = `rhythm.${kind}`;
    if (this.deps.store.feedback.mutedCategories(scope).includes(category)) return false;
    const now = this.now();
    return (
      this.deps.store.nudges.create(scope, {
        matterId: null,
        dedupeKey: `${category}:${this.dayKey()}`,
        category,
        tier,
        title,
        body,
        actions: [Action.ask('展开聊聊', prompt)],
        notBefore: now,
        // 节奏内容只在当天有意义
        expiresAt: localDayRange(now, this.opts.timezone).end,
        attempt: 1,
      }) !== undefined
    );
  }

  /** 早安简报：只列今天要处理的；没有就不推送（不打扰是管家的基本修养）。 */
  morning(scope: Scope): boolean {
    const now = this.now();
    const b = buildBriefing(this.deps.store, scope, this.opts.timezone, now);
    const today = localDayRange(now, this.opts.timezone);
    const reminders = this.deps.store.reminders
      .list(scope, { from: today.start, to: today.end })
      .filter((r) => r.status === 'active');
    const urgent = b.items.filter((i) => i.urgent);
    const lines = [
      ...urgent.slice(0, 4).map((i) => `· ${i.title}${i.why ? `（${i.why}）` : ''}`),
      ...reminders
        .slice(0, 3)
        .map(
          (r) => `· ${formatLocal(new Date(r.dueAt), this.opts.timezone).slice(11, 16)} ${r.title}`,
        ),
    ];
    if (lines.length === 0) return false;
    const count = urgent.length + reminders.length;
    return this.create(
      scope,
      'morning',
      'moment',
      `早安，今天有 ${count} 件事`,
      lines.join('\n'),
      '把今天要处理的事按顺序帮我排一下，哪些可以顺路一起办',
    );
  }

  /** 晚间汇报：今天管家做了什么 + 明天要注意的。两者都没有时不生成。 */
  evening(scope: Scope): boolean {
    const now = this.now();
    const today = localDayRange(now, this.opts.timezone);
    const tomorrow = localDayRange(now, this.opts.timezone, 1);
    const done = describeCounts(this.deps.store.journal.counts(scope, today.start, today.end));
    const next = this.deps.store.matters
      .list(scope, { status: 'open', limit: 50 })
      .filter(
        (m) => m.dueAt && new Date(m.dueAt) >= tomorrow.start && new Date(m.dueAt) < tomorrow.end,
      )
      .map((m) => m.title);
    const nextReminders = this.deps.store.reminders
      .list(scope, { from: tomorrow.start, to: tomorrow.end })
      .filter((r) => r.status === 'active')
      .map((r) => r.title);
    const tomorrowItems = [...next, ...nextReminders];
    if (!done && tomorrowItems.length === 0) return false;
    const body = [
      done ? `今天帮你${done}` : undefined,
      tomorrowItems.length ? `明天：${tomorrowItems.slice(0, 4).join('、')}` : undefined,
    ]
      .filter(Boolean)
      .join('\n');
    return this.create(
      scope,
      'evening',
      'digest',
      '今天的汇报',
      body,
      '今天帮我做了哪些事？明天有什么需要提前准备的？',
    );
  }

  /** 周报：总是生成（进简报，不强推）。 */
  weekly(scope: Scope): boolean {
    const now = this.now();
    const end = localDayRange(now, this.opts.timezone).end;
    const start = new Date(end.getTime() - 7 * DAY);
    const prevStart = new Date(start.getTime() - 7 * DAY);
    const week = this.deps.store.finance.summary(scope, start, end);
    const prev = this.deps.store.finance.summary(scope, prevStart, start);
    const counts = this.deps.store.journal.counts(scope, start, end);
    const nextWeek = this.deps.store.matters
      .list(scope, { status: 'open', limit: 50 })
      .filter(
        (m) =>
          m.dueAt &&
          new Date(m.dueAt) >= end &&
          new Date(m.dueAt) < new Date(end.getTime() + 7 * DAY),
      );

    const lines: string[] = [];
    if (week.totalOut > 0) {
      const delta =
        prev.totalOut > 0
          ? Math.round(((week.totalOut - prev.totalOut) / prev.totalOut) * 100)
          : null;
      lines.push(
        `支出 ${yuan(week.totalOut)}` +
          (delta !== null ? `，比上周${delta >= 0 ? '多' : '少'} ${Math.abs(delta)}%` : '') +
          (week.byCategory[0] ? `，${week.byCategory[0].category}最多` : ''),
      );
    }
    const done = describeCounts(counts);
    if (done) lines.push(`这周管家${done}`);
    for (const g of this.deps.goals?.focus() ?? []) {
      const progress = this.deps.store.journal.goalProgress(scope.householdId, g.id, start, end);
      if (progress.length) lines.push(`${g.title}：${progress[0]?.summary}`);
    }
    if (nextWeek.length)
      lines.push(
        `下周到期：${nextWeek
          .slice(0, 4)
          .map((m) => m.title)
          .join('、')}`,
      );
    if (lines.length === 0) lines.push('这周比较平静，没有需要你操心的事');

    return this.create(
      scope,
      'weekly',
      'digest',
      '本周回顾',
      lines.join('\n'),
      '帮我回顾一下这周：钱花得怎么样、重点目标有什么进展、下周要注意什么',
    );
  }
}
