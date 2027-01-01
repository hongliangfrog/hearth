import type { Logger } from '@hearth/core';
import { formatLocal, fromLocalParts, localDayRange, toLocalParts } from '@hearth/core';
import type { Notifier } from '@hearth/notify';
import type { Matter, NudgeAction, NudgeInput, NudgeTier, Scope, Store } from '@hearth/store';
import { APP_12306, Action, ISSUER_APPS } from './actions.js';

/*
 * 主动引擎（docs/NEXT_ITERATION.md 第 4 章）
 *
 * 1. 规划（plan）：事务变化或定时扫描时，为每个进行中的事务生成“推送计划”（何时、以什么档位、说什么、带哪些动作）。
 * 2. 投放（deliver）：到点的推送经过打扰预算过滤后，才真正发到手机；其余进入今天页或简报。
 * 3. 情境（onPresence）：离家 / 到家时，把“合适时刻”档的推送提前到现在。
 * 4. 反馈：用户对某类推送点“没用”或“别再提醒”，该类自动降档或静默。
 *
 * 全部为确定性规则：不调用模型，结果可预测、可测试。
 */

export interface ProactiveOptions {
  timezone: string;
  /** 免打扰时段（本地小时，[start, end)），默认 22:30–07:30 */
  quietStart: { hour: number; minute: number };
  quietEnd: { hour: number; minute: number };
  /** 每天主动推送（now / moment）的上限 */
  dailyLimit: number;
}

export const DEFAULT_PROACTIVE: Omit<ProactiveOptions, 'timezone'> = {
  quietStart: { hour: 22, minute: 30 },
  quietEnd: { hour: 7, minute: 30 },
  dailyLimit: 5,
};

/** 每个事务最多提醒的次数（不含简报） */
const MAX_ATTEMPTS = 3;
const HOUR = 3_600_000;

interface Plan {
  category: string;
  tier: NudgeTier;
  at: Date;
  expiresAt?: Date;
  title: string;
  body: string;
  actions: NudgeAction[];
  /** 是否可以因为“离家 / 到家”提前 */
  presence?: 'leave' | 'arrive';
}

/**
 * 目标视角（由 @hearth/goals 的 GoalService 实现）。主动引擎只依赖这个窄接口，
 * 不依赖宪章的具体格式，目标系统可以独立演进。
 */
export interface GoalLens {
  /** 与该事务相关的未休眠目标（按层级从高到低） */
  linkedGoals(subject: {
    matterKind?: string;
    text?: string;
  }): Array<{ id: string; effectiveTier: 'focus' | 'watch' | 'dormant' }>;
}

/** 主人在 App 里设的偏好（docs/ENTERPRISE_ROUNDS.md R1.1、R1.2）。每次投放时读取，改了立即生效。 */
export interface RuntimeProactivePrefs {
  quietStart?: { hour: number; minute: number };
  quietEnd?: { hour: number; minute: number };
  dailyLimit?: number;
  /** 暂停中：不主动推送（到点的推送顺延，暂停结束后再投放） */
  paused?: boolean;
  /** quiet：只推“立即”档，其余进简报 */
  proactivity?: 'quiet' | 'balanced' | 'active';
}

export class ProactiveEngine {
  private readonly base: ProactiveOptions;

  constructor(
    private readonly deps: {
      store: Store;
      notifier: Notifier;
      logger: Logger;
      now?: () => Date;
      goals?: GoalLens;
      /** 推送前把条目式内容改写成两三句口语（模型）；返回 undefined 用原文 */
      polish?: (
        scope: { householdId: string; memberId: string },
        title: string,
        body: string,
      ) => Promise<string | undefined>;
      /** 运行时偏好（免打扰、每日上限、暂停、主动程度） */
      prefs?: () => RuntimeProactivePrefs;
    },
    options: Partial<ProactiveOptions> & { timezone: string },
  ) {
    this.base = { ...DEFAULT_PROACTIVE, ...options };
  }

  /** 配置默认值叠加主人偏好。 */
  private get opts(): ProactiveOptions {
    const p = this.deps.prefs?.() ?? {};
    return {
      ...this.base,
      ...(p.quietStart ? { quietStart: p.quietStart } : {}),
      ...(p.quietEnd ? { quietEnd: p.quietEnd } : {}),
      ...(p.dailyLimit !== undefined ? { dailyLimit: p.dailyLimit } : {}),
    };
  }

  /**
   * 目标层级 → 推送档位（BUTLER_VISION 2.4）：
   * - 关联到重点目标：按计划档位；
   * - 只关联到守望目标：只有“立即”档保留推送，其余进入简报；
   * - 没有关联到任何目标：按计划档位（避免漏掉宪章尚未覆盖的重要事项）。
   * 返回 undefined 表示不生成（目前不会出现：休眠目标已被 linkedGoals 排除）。
   */
  private goalTier(goals: Array<{ effectiveTier: string }>, planned: NudgeTier): NudgeTier {
    if (goals.length === 0) return planned;
    if (goals.some((g) => g.effectiveTier === 'focus')) return planned;
    return planned === 'now' ? 'now' : planned === 'log' ? 'log' : 'digest';
  }

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  // -------------------------------------------------------------------------
  // 规划
  // -------------------------------------------------------------------------

  /** 事务新建或变化时调用：生成它的推送计划。已结案的事务取消未投放的推送。 */
  plan(scope: Scope, matter: Matter): void {
    if (matter.status !== 'open') {
      this.deps.store.nudges.cancelForMatter(matter.id);
      return;
    }
    const muted = new Set(this.deps.store.feedback.mutedCategories(scope));
    const goals =
      this.deps.goals?.linkedGoals({
        matterKind: matter.kind,
        text: `${matter.title} ${matter.detail ?? ''}`,
      }) ?? [];
    if (goals.length > 0)
      this.deps.store.matterGoals.link(
        matter.id,
        goals.map((g) => g.id),
      );
    for (const p of this.plansFor(matter)) {
      if (muted.has(p.category)) continue;
      const attempt = this.deps.store.nudges.attempts(matter.id, p.category) + 1;
      if (attempt > MAX_ATTEMPTS) continue;
      const input: NudgeInput = {
        matterId: matter.id,
        goalId: goals[0]?.id,
        category: p.category,
        tier: this.adjustTier(scope, p.category, this.goalTier(goals, p.tier)),
        title: p.title,
        body: p.body,
        actions: p.actions,
        notBefore: p.at,
        expiresAt: p.expiresAt,
        attempt,
      };
      // 同一事务同一类别，只保留一个待投放计划：已有未投放的就不再重复生成
      if (this.hasPending(scope, matter.id, p.category)) continue;
      this.deps.store.nudges.create(scope, input);
    }
  }

  /**
   * 动账异常（money.anomaly）：大额支出、自动续费立即或在简报中提示。
   * 与事务无关，直接生成推送（matterId 为空，按 signalId 去重）。
   */
  onPayment(
    scope: Scope,
    p: {
      signalId: string;
      amount: number;
      merchant?: string;
      direction: 'out' | 'in';
      subscription: boolean;
      largeThreshold?: number;
    },
  ): void {
    if (p.direction !== 'out') return;
    const muted = new Set(this.deps.store.feedback.mutedCategories(scope));
    const goals = this.deps.goals?.linkedGoals({ text: '自动续费 会员' }) ?? [];
    const threshold = p.largeThreshold ?? 2000;
    const who = p.merchant ?? '未知商户';
    const amount = `¥${p.amount.toLocaleString('zh-CN', { minimumFractionDigits: 2 })}`;
    const now = this.now();
    const expiresAt = new Date(now.getTime() + 3 * 24 * HOUR);
    const plans: NudgeInput[] = [];
    if (p.amount >= threshold && !muted.has('payment.large')) {
      plans.push({
        matterId: null,
        goalId: goals[0]?.id,
        dedupeKey: `payment.large:${p.signalId}`,
        notBefore: now,
        expiresAt,
        attempt: 1,
        category: 'payment.large',
        tier: 'now',
        title: `一笔大额支出：${amount}`,
        body: `${who} · 如果不是你本人操作，请尽快联系银行`,
        actions: [Action.ask('问问管家', `刚才在${who}支出${amount}，帮我看看这笔钱`)],
      });
    }
    if (p.subscription && !muted.has('payment.subscription')) {
      plans.push({
        matterId: null,
        goalId: goals[0]?.id,
        dedupeKey: `payment.subscription:${p.signalId}`,
        notBefore: now,
        expiresAt: new Date(now.getTime() + 7 * 24 * HOUR),
        attempt: 1,
        category: 'payment.subscription',
        tier: 'digest',
        title: `自动续费：${who}`,
        body: `${amount} · 还在用吗？不用的话可以取消`,
        actions: [Action.ask('还要不要续', `${who}自动续费了${amount}，帮我判断要不要取消`)],
      });
    }
    for (const plan of plans) this.deps.store.nudges.create(scope, plan);
  }

  /** 定时扫描所有进行中的事务（补充因时间推移而产生的新计划，例如“还款前一天”）。 */
  planAll(): void {
    for (const m of this.deps.store.matters.allOpen()) {
      this.plan({ householdId: m.householdId, memberId: m.ownerMemberId }, m);
    }
  }

  private hasPending(scope: Scope, matterId: string, category: string): boolean {
    return (
      (this.deps.store.db
        .prepare<
          [string, string, string, string],
          { n: number }
        >("SELECT COUNT(*) AS n FROM nudge WHERE household_id = ? AND owner_member_id = ? AND matter_id = ? AND category = ? AND status = 'pending'")
        .get(scope.householdId, scope.memberId, matterId, category)?.n ?? 0) > 0
    );
  }

  /** 根据反馈调整档位：“没用”多于“有用”时降一档。 */
  private adjustTier(scope: Scope, category: string, tier: NudgeTier): NudgeTier {
    const s = this.deps.store.feedback.stats(scope, category);
    if (s.useless >= 2 && s.useless > s.useful) {
      const order: NudgeTier[] = ['now', 'moment', 'digest', 'log'];
      return order[Math.min(order.indexOf(tier) + 1, order.length - 1)] ?? tier;
    }
    return tier;
  }

  /** 各类事务的推送规则。时间一律按家庭时区计算。 */
  private plansFor(m: Matter): Plan[] {
    const now = this.now();
    const tz = this.opts.timezone;
    const f = m.fields as Record<string, string | number | undefined>;
    const plans: Plan[] = [];

    switch (m.kind) {
      case 'parcel': {
        if (f['state'] !== 'arrived') break;
        const code = f['code'] ? String(f['code']) : undefined;
        const station = f['station'] ? String(f['station']) : undefined;
        const actions: NudgeAction[] = [];
        if (code) actions.push(Action.copy('复制取件码', code));
        if (station) actions.push(Action.navigate('导航到驿站', station));
        actions.push(Action.done('已取件', m.id));
        const body = [code ? `取件码 ${code}` : '', station].filter(Boolean).join(' · ');
        // 到站时：合适时刻（离家或到家时提醒）；兜底在当天 18:30，驿站通常 21:00 关门
        plans.push({
          category: 'parcel.pickup',
          tier: 'moment',
          at: this.atLocal(now, 18, 30, now),
          expiresAt: this.atLocal(now, 21, 30, now, 2),
          title: '有快递可以取了',
          body,
          actions,
          presence: 'arrive',
        });
        break;
      }

      case 'bill': {
        if (!m.dueAt) break;
        const due = new Date(m.dueAt);
        const issuer = f['issuer'] ? String(f['issuer']) : undefined;
        const pkg = issuer ? ISSUER_APPS[issuer] : undefined;
        const actions: NudgeAction[] = [];
        if (pkg) actions.push(Action.openApp(`打开${issuer}`, pkg, issuer ?? '银行'));
        actions.push(Action.done('已还款', m.id));
        const amount =
          typeof f['amount'] === 'number'
            ? `¥${(f['amount'] as number).toLocaleString('zh-CN', { minimumFractionDigits: 2 })}`
            : '';
        const dueLabel = formatLocal(due, tz).slice(5, 10).replace('-', '月') + '日';
        // 提前 3 天进入简报；前一天晚上 20:00 提醒；当天上午 10:00 再提醒一次
        plans.push({
          category: 'bill.upcoming',
          tier: 'digest',
          at: new Date(Math.max(now.getTime(), due.getTime() - 3 * 24 * HOUR)),
          expiresAt: due,
          title: `${issuer ?? '账单'}快到期了`,
          body: [amount, `${dueLabel}到期`].filter(Boolean).join(' · '),
          actions,
        });
        plans.push({
          category: 'bill.due',
          tier: 'now',
          at: this.atLocal(new Date(due.getTime() - 24 * HOUR), 20, 0, now),
          expiresAt: new Date(due.getTime() + 12 * HOUR),
          title: `明天是${issuer ?? '账单'}还款日`,
          body:
            [amount, f['cardTail'] ? `尾号 ${f['cardTail']}` : ''].filter(Boolean).join(' · ') ||
            '别忘了还款',
          actions,
        });
        break;
      }

      case 'trip': {
        if (!m.dueAt) break;
        const depart = new Date(m.dueAt);
        const actions: NudgeAction[] = [
          Action.calendar(
            '加入日历',
            m.title,
            m.dueAt,
            undefined,
            f['from'] ? String(f['from']) : undefined,
            m.detail ?? undefined,
          ),
        ];
        if (f['mode'] === 'train')
          actions.push(Action.openApp('打开 12306', APP_12306, '铁路12306'));
        if (f['from']) actions.push(Action.navigate('导航到车站', String(f['from'])));
        const departLocal = formatLocal(depart, tz);
        // 一进来就提示加入日历（简报）；出发前一晚 20:00 提醒；出发前 3 小时再提醒
        plans.push({
          category: 'trip.saved',
          tier: 'digest',
          at: now,
          expiresAt: depart,
          title: `行程已记下：${m.title}`,
          body: `${departLocal} 出发${m.detail ? ` · ${m.detail}` : ''}`,
          actions,
        });
        plans.push({
          category: 'trip.eve',
          tier: 'now',
          at: this.atLocal(new Date(depart.getTime() - 24 * HOUR), 20, 0, now),
          expiresAt: depart,
          title: `明天出发：${m.title}`,
          body: `${departLocal.slice(11, 16)} 出发${m.detail ? ` · ${m.detail}` : ''}`,
          actions: [
            ...actions,
            Action.alarm('设个闹钟', this.alarmBefore(depart, 2.5), `出发：${m.title}`),
          ],
        });
        plans.push({
          category: 'trip.soon',
          tier: 'now',
          at: new Date(depart.getTime() - 3 * HOUR),
          expiresAt: depart,
          title: `3 小时后出发：${m.title}`,
          body: m.detail ?? '',
          actions,
        });
        break;
      }

      case 'appointment': {
        if (!m.dueAt) break;
        const at = new Date(m.dueAt);
        const org = f['org'] ? String(f['org']) : undefined;
        const actions: NudgeAction[] = [
          Action.calendar('加入日历', m.title, m.dueAt, undefined, org),
        ];
        if (org) actions.push(Action.navigate('导航', org));
        plans.push({
          category: 'appointment.eve',
          tier: 'now',
          at: this.atLocal(new Date(at.getTime() - 24 * HOUR), 20, 0, now),
          expiresAt: at,
          title: `明天：${m.title}`,
          body: `${formatLocal(at, tz).slice(11, 16)}${/医院|诊所/.test(org ?? '') ? ' · 记得带身份证和医保卡' : ''}`,
          actions,
        });
        break;
      }
    }

    // 已经过期的计划不生成
    return plans.filter((p) => !p.expiresAt || p.expiresAt.getTime() > now.getTime());
  }

  /** 某天的本地 hh:mm；如果已经过去且 notBeforeNow，返回 now。extraDays 用于“今天之后第 N 天”。 */
  private atLocal(day: Date, hour: number, minute: number, notBefore: Date, extraDays = 0): Date {
    const p = toLocalParts(day, this.opts.timezone);
    const t = fromLocalParts(
      { year: p.year, month: p.month, day: p.day + extraDays, hour, minute, second: 0 },
      this.opts.timezone,
    );
    return t.getTime() < notBefore.getTime() ? notBefore : t;
  }

  /** 出发前 N 小时的本地时间（闹钟动作用）。 */
  private alarmBefore(depart: Date, hours: number): string {
    return formatLocal(new Date(depart.getTime() - hours * HOUR), this.opts.timezone).slice(0, 16);
  }

  // -------------------------------------------------------------------------
  // 投放
  // -------------------------------------------------------------------------

  /**
   * 投放到点的推送：
   * - digest / log：不推送，只出现在今天页和简报；
   * - now / moment：检查免打扰和每日上限，通过后推送；否则顺延到免打扰结束后。
   */
  async deliverDue(): Promise<number> {
    const now = this.now();
    this.deps.store.nudges.expireOld(now);
    let sent = 0;
    for (const n of this.deps.store.nudges.due(now)) {
      const scope = { householdId: n.householdId, memberId: n.ownerMemberId };
      if (n.tier === 'digest' || n.tier === 'log') {
        this.deps.store.nudges.markDelivered(n.id, now);
        continue;
      }
      if (this.inQuietHours(now)) {
        this.postpone(n.id, this.quietEndAfter(now));
        continue;
      }
      const prefs = this.deps.prefs?.() ?? {};
      // 暂停管家：先不推，30 分钟后再看（暂停结束后自然投放）
      if (prefs.paused) {
        this.postpone(n.id, new Date(now.getTime() + 30 * 60_000));
        continue;
      }
      // 安静模式：只有“立即”档推送，其余进简报
      if (prefs.proactivity === 'quiet' && n.tier !== 'now') {
        this.deps.store.db.prepare("UPDATE nudge SET tier = 'digest' WHERE id = ?").run(n.id);
        this.deps.store.nudges.markDelivered(n.id, now);
        continue;
      }
      const { start } = localDayRange(now, this.opts.timezone);
      if (this.deps.store.nudges.deliveredSince(scope, start) >= this.opts.dailyLimit) {
        // 超出当天上限：降为简报，不推送
        this.deps.store.db.prepare("UPDATE nudge SET tier = 'digest' WHERE id = ?").run(n.id);
        this.deps.store.nudges.markDelivered(n.id, now);
        continue;
      }
      // V4：节奏类推送（早安 / 晚间 / 周报）交给模型改写成口语，失败保持原文
      let body = n.body;
      if (this.deps.polish && n.category.startsWith('rhythm.')) {
        body = (await this.deps.polish(scope, n.title, n.body).catch(() => undefined)) ?? n.body;
      }
      const ok = await this.deps.notifier.send(n.ownerMemberId, {
        title: n.title,
        body,
        priority: n.tier === 'now' ? 4 : 3,
        tags: ['sparkles'],
        ref: { nudgeId: n.id, ...(n.matterId ? { matterId: n.matterId } : {}) },
      });
      if (ok) {
        this.deps.store.nudges.markDelivered(n.id, now);
        this.deps.store.journal.add(scope, {
          kind: 'nudge.sent',
          summary: `提醒了你：${n.title}`,
          matterId: n.matterId,
          goalId: n.goalId,
          at: now,
        });
        sent++;
      }
    }
    return sent;
  }

  /**
   * 稍后提醒的目标时间（docs/BUTLER_UPGRADE.md 3.5）：
   * 1h = 一小时后；tonight = 今晚 20:00（已过则一小时后）；tomorrow = 明早免打扰结束时。
   * 结果落在免打扰时段内时顺延到免打扰结束。
   */
  snoozeUntil(option: '1h' | 'tonight' | 'tomorrow'): Date {
    const now = this.now();
    let at: Date;
    switch (option) {
      case '1h':
        at = new Date(now.getTime() + HOUR);
        break;
      case 'tonight': {
        const p = toLocalParts(now, this.opts.timezone);
        const eight = fromLocalParts({ ...p, hour: 20, minute: 0, second: 0 }, this.opts.timezone);
        at = eight.getTime() > now.getTime() + 10 * 60_000 ? eight : new Date(now.getTime() + HOUR);
        break;
      }
      case 'tomorrow': {
        const p = toLocalParts(now, this.opts.timezone);
        at = fromLocalParts(
          {
            ...p,
            day: p.day + 1,
            hour: this.opts.quietEnd.hour,
            minute: this.opts.quietEnd.minute,
            second: 0,
          },
          this.opts.timezone,
        );
        break;
      }
    }
    return this.inQuietHours(at) ? this.quietEndAfter(at) : at;
  }

  private postpone(id: string, to: Date): void {
    this.deps.store.db
      .prepare('UPDATE nudge SET not_before = ? WHERE id = ?')
      .run(to.toISOString(), id);
  }

  inQuietHours(at: Date): boolean {
    const p = toLocalParts(at, this.opts.timezone);
    const m = p.hour * 60 + p.minute;
    const s = this.opts.quietStart.hour * 60 + this.opts.quietStart.minute;
    const e = this.opts.quietEnd.hour * 60 + this.opts.quietEnd.minute;
    return s > e ? m >= s || m < e : m >= s && m < e;
  }

  private quietEndAfter(at: Date): Date {
    const p = toLocalParts(at, this.opts.timezone);
    const endToday = fromLocalParts(
      { ...p, hour: this.opts.quietEnd.hour, minute: this.opts.quietEnd.minute, second: 0 },
      this.opts.timezone,
    );
    return endToday.getTime() > at.getTime()
      ? endToday
      : fromLocalParts(
          {
            ...p,
            day: p.day + 1,
            hour: this.opts.quietEnd.hour,
            minute: this.opts.quietEnd.minute,
            second: 0,
          },
          this.opts.timezone,
        );
  }

  // -------------------------------------------------------------------------
  // 情境
  // -------------------------------------------------------------------------

  /**
   * 到家 / 离家事件：把“合适时刻”档中与之匹配的推送提前到现在。
   * 例如下班离开公司（离家状态不变）不触发；回到家（连上家里 Wi-Fi）时提醒还没取的快递——
   * 快递通常放在小区驿站，到家时顺路去取最合适。
   */
  onPresence(scope: Scope, atHome: boolean): number {
    const { changed } = this.deps.store.presence.set(scope, atHome);
    if (!changed || !atHome) return 0;
    const now = this.now().toISOString();
    return this.deps.store.db
      .prepare(
        "UPDATE nudge SET not_before = ? WHERE household_id = ? AND owner_member_id = ? AND status = 'pending' AND tier = 'moment' AND category = 'parcel.pickup' AND not_before > ?",
      )
      .run(now, scope.householdId, scope.memberId, now).changes;
  }
}
