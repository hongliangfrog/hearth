import { formatLocal } from '@hearth/core';
import type { Matter, Scope, Store } from '@hearth/store';
import { Action } from './actions.js';

/*
 * 事务总账巡检与升级（需求 7.3、14.2）：自主管家醒来时先扫一遍事务总账。
 *
 *   到点的      next_at 已到 → 提醒管家去推进（把事务标为"该办了"，放进工作台）
 *   等外部超时  phase=waiting 且 next_at 已过 → 第一次催办（管家可以起草催办话术，发送仍由主人点）
 *   催办后仍没回音 → 升级为"等你决定"（phase=decide），并给主人一条推送带选项
 *   截止临近且没人在办 → 升级给主人
 *
 * 升级阶梯：等外部 → 催办 → 等你决定。每一级只触发一次（用 matter_event 记录级别，幂等）。
 * 纯规则，不调模型，所以模型挂了也不会漏。
 */

const DAY = 86_400_000;

export type EscalationStep = 'due_next' | 'nudge_external' | 'ask_owner' | 'deadline_unowned';

export interface Escalation {
  matterId: string;
  step: EscalationStep;
  reason: string;
}

export interface LedgerView {
  id: string;
  status: Matter['status'];
  phase: Matter['phase'];
  assignee: string | null;
  nextAt: string | null;
  deadlineAt: string | null;
  waitingOn: string | null;
  /** 已经发生过的升级级别（从 matter_event 读出） */
  done: ReadonlySet<EscalationStep>;
}

/**
 * 纯函数：一件事务此刻该升到哪一级（没有则 undefined）。
 * 阶梯只往前走：催办过才会问主人，问过就不再重复。
 */
export function nextEscalation(m: LedgerView, now: Date): Escalation | undefined {
  if (m.status !== 'open' || m.phase === 'paused') return undefined;
  const t = now.getTime();
  const nextAt = m.nextAt ? Date.parse(m.nextAt) : NaN;
  const deadline = m.deadlineAt ? Date.parse(m.deadlineAt) : NaN;

  // 等外部：超时 → 催办；催办后再过一段时间仍没回音 → 问主人
  if (m.phase === 'waiting' && !Number.isNaN(nextAt) && nextAt <= t) {
    if (!m.done.has('nudge_external')) {
      return { matterId: m.id, step: 'nudge_external', reason: `等${m.waitingOn ?? '对方'}回复已经超时，该催一下了` };
    }
    // 催办后 2 天没动静
    const overdueDays = (t - nextAt) / DAY;
    if (overdueDays >= 2 && !m.done.has('ask_owner')) {
      return { matterId: m.id, step: 'ask_owner', reason: `催过了，${m.waitingOn ?? '对方'}仍没有回音，需要你拿主意` };
    }
    return undefined;
  }

  // 截止在 3 天内，而且不是管家在办、也不在等你决定：别让它没人管
  if (!Number.isNaN(deadline) && deadline - t <= 3 * DAY && deadline > t) {
    if (m.assignee !== 'steward' && m.phase !== 'decide' && !m.done.has('deadline_unowned')) {
      return { matterId: m.id, step: 'deadline_unowned', reason: '3 天内就要截止，目前没有人在跟进' };
    }
  }

  // 普通的"下一步到点了"
  if (m.phase === 'active' && !Number.isNaN(nextAt) && nextAt <= t && !m.done.has('due_next')) {
    return { matterId: m.id, step: 'due_next', reason: '下一步到点了' };
  }
  return undefined;
}

const STEP_KIND: Record<EscalationStep, string> = {
  due_next: 'escalation.due_next',
  nudge_external: 'escalation.nudge',
  ask_owner: 'escalation.ask_owner',
  deadline_unowned: 'escalation.deadline',
};

/** 把 matter_event 里的升级记录还原成"已发生"集合。只看最近一次 nextAt 之后的，这样 nextAt 改期后会重新计。 */
export function doneSteps(
  events: ReadonlyArray<{ kind: string; createdAt: string }>,
  since: string | null,
): Set<EscalationStep> {
  const out = new Set<EscalationStep>();
  for (const e of events) {
    if (since && e.createdAt < since) continue;
    for (const [step, kind] of Object.entries(STEP_KIND) as Array<[EscalationStep, string]>) {
      if (e.kind === kind) out.add(step);
    }
  }
  return out;
}

export class MatterEscalator {
  constructor(
    private readonly deps: { store: Store; timezone: string; now?: () => Date },
  ) {}

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 扫描总账，执行到期的升级。返回执行过的升级。 */
  tick(): Escalation[] {
    const { store } = this.deps;
    const now = this.now();
    const out: Escalation[] = [];
    for (const m of store.matters.allOpen()) {
      const scope: Scope = { householdId: m.householdId, memberId: m.ownerMemberId };
      const events = store.matters.events(scope, m.id, 50);
      const done = doneSteps(events, m.nextAt);
      const esc = nextEscalation(
        {
          id: m.id,
          status: m.status,
          phase: m.phase,
          assignee: m.assignee,
          nextAt: m.nextAt,
          deadlineAt: m.deadlineAt,
          waitingOn: m.waitingOn,
          done,
        },
        now,
      );
      if (!esc) continue;
      this.apply(scope, m, esc, now);
      out.push(esc);
    }
    return out;
  }

  private apply(scope: Scope, m: Matter, esc: Escalation, now: Date): void {
    const { store, timezone } = this.deps;
    store.matters.addEvent(scope, m.id, {
      actor: 'system',
      kind: STEP_KIND[esc.step],
      summary: esc.reason,
      data: { step: esc.step },
    });
    switch (esc.step) {
      case 'due_next':
        // 不打扰主人：只把事务留在管家工作台里（steward 下次醒来会看到 next_at 已到）
        return;
      case 'nudge_external': {
        store.nudges.create(scope, {
          matterId: m.id,
          dedupeKey: `escalate:nudge:${m.id}:${m.nextAt ?? ''}`,
          category: 'matter.escalate',
          tier: 'digest',
          title: `该催一下了：${m.title}`,
          body: `等${m.waitingOn ?? '对方'}回复已经超时。要我起草一条催办吗？`,
          actions: [Action.ask('帮我起草催办', `「${m.title}」已经等${m.waitingOn ?? '对方'}很久了，帮我起草一条礼貌的催办消息`)],
          notBefore: now,
          expiresAt: new Date(now.getTime() + 2 * DAY),
          attempt: 1,
        });
        return;
      }
      case 'ask_owner': {
        // 升级为"等你决定"：出现在今天页，并推送
        store.matters.patchLedger(scope, m.id, { phase: 'decide', nextAction: '请你决定怎么办', nextAt: null });
        store.nudges.create(scope, {
          matterId: m.id,
          dedupeKey: `escalate:ask:${m.id}:${m.nextAt ?? ''}`,
          category: 'matter.escalate',
          tier: 'now',
          title: `需要你拿主意：${m.title}`,
          body: `催过了，${m.waitingOn ?? '对方'}还是没有回音。`,
          actions: [
            Action.ask('换个办法', `「${m.title}」对方一直没回，帮我想想换个办法`),
            Action.done('不用办了', m.id),
          ],
          notBefore: now,
          expiresAt: new Date(now.getTime() + 3 * DAY),
          attempt: 1,
        });
        return;
      }
      case 'deadline_unowned': {
        const when = m.deadlineAt ? formatLocal(new Date(m.deadlineAt), timezone).slice(5, 16) : '';
        store.nudges.create(scope, {
          matterId: m.id,
          dedupeKey: `escalate:deadline:${m.id}:${m.deadlineAt ?? ''}`,
          category: 'matter.escalate',
          tier: 'now',
          title: `快到期了：${m.title}`,
          body: `${when} 截止，还没人在跟进。要我接手吗？`,
          actions: [Action.ask('交给管家', `「${m.title}」快到期了，你来接手跟进`), Action.done('我自己办好了', m.id)],
          notBefore: now,
          expiresAt: m.deadlineAt ? new Date(m.deadlineAt) : new Date(now.getTime() + DAY),
          attempt: 1,
        });
        return;
      }
    }
  }
}
