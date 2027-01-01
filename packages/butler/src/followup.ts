import { formatLocal } from '@hearth/core';
import type { Matter, Scope, Store } from '@hearth/store';
import { Action } from './actions.js';

/*
 * 事务闭环回访（docs/CAPABILITY_GAPS.md 6）：期限过了还没结案的事，管家主动问“办了吗”。
 * - 过期 2 小时后第一次回访（进简报，带“办好了 / 不用管了 / 改期”）；
 * - 过期 2 天仍未处理：再推送一次（now 档，受每日上限约束）；
 * - 过期 14 天：自动标记为“不用管了”，写入管家日志（可撤销），避免今天页堆满陈年旧事。
 * 快递按“到站 3 天未取”回访（驿站通常 3~7 天退回）。
 */

const HOUR = 3_600_000;
const DAY = 24 * HOUR;

export class MatterFollowUp {
  constructor(
    private readonly deps: { store: Store; now?: () => Date },
    private readonly tz: string,
  ) {}

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 扫描所有进行中的事务。返回本轮生成的回访数与自动归档数。 */
  tick(): { asked: number; archived: number } {
    let asked = 0;
    let archived = 0;
    const now = this.now();
    for (const m of this.deps.store.matters.allOpen()) {
      const scope = { householdId: m.householdId, memberId: m.ownerMemberId };
      const overdueMs = this.overdueFor(m, now);
      if (overdueMs === undefined || overdueMs < 2 * HOUR) continue;
      if (overdueMs >= 14 * DAY) {
        this.archive(scope, m, now);
        archived++;
        continue;
      }
      const second = overdueMs >= 2 * DAY;
      if (this.ask(scope, m, now, second)) asked++;
    }
    return { asked, archived };
  }

  /** 事务已经“过期”多久；没有期限的事务不回访（待办除外：创建 7 天后问一次）。 */
  private overdueFor(m: Matter, now: Date): number | undefined {
    if (m.kind === 'parcel') {
      if (m.fields['state'] !== 'arrived') return undefined;
      return now.getTime() - new Date(m.updatedAt).getTime() - 3 * DAY + 2 * HOUR;
    }
    if (m.dueAt) return now.getTime() - new Date(m.dueAt).getTime();
    if (m.kind === 'todo')
      return now.getTime() - new Date(m.createdAt).getTime() - 7 * DAY + 2 * HOUR;
    return undefined;
  }

  private ask(scope: Scope, m: Matter, now: Date, second: boolean): boolean {
    const due = m.dueAt
      ? formatLocal(new Date(m.dueAt), this.tz).slice(5, 16).replace('-', '月').replace(' ', '日 ')
      : undefined;
    const title =
      m.kind === 'parcel'
        ? `快递还没取：${m.title.replace(/^取快递 · /, '')}`
        : `${m.title}，办了吗？`;
    const body =
      m.kind === 'parcel'
        ? `${m.detail ?? ''}${m.detail ? ' · ' : ''}驿站一般 3~7 天会退回`
        : due
          ? `原定 ${due}`
          : '交给管家有一周了';
    return (
      this.deps.store.nudges.create(scope, {
        matterId: m.id,
        dedupeKey: `followup:${m.id}:${second ? 2 : 1}`,
        category: 'matter.followup',
        tier: second ? 'now' : 'digest',
        title,
        body,
        actions: [
          Action.done('办好了', m.id),
          Action.ask('改个时间', `「${m.title}」还没办，帮我改到合适的时间`),
        ],
        notBefore: now,
        expiresAt: new Date(now.getTime() + 2 * DAY),
        attempt: second ? 2 : 1,
      }) !== undefined
    );
  }

  private archive(scope: Scope, m: Matter, now: Date): void {
    this.deps.store.matters.setStatus(scope, m.id, 'dismissed');
    this.deps.store.nudges.cancelForMatter(m.id);
    this.deps.store.journal.add(scope, {
      kind: 'matter.closed',
      summary: `过期两周未处理，先收起：${m.title}`,
      matterId: m.id,
      undo: { type: 'matter_close', matterId: m.id },
      at: now,
    });
  }
}
