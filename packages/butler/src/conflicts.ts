import { formatLocal, localDayRange } from '@hearth/core';
import type { Scope, Store } from '@hearth/store';
import { Action } from './actions.js';

/*
 * 日程冲突（docs/ITERATIONS.md V4）：手机日历与有时间的事务（预约、行程）在未来 7 天内重叠时，
 * 提前一次告诉主人。同一对冲突只提醒一次（dedupeKey 由两件事的标识和时间组成）。
 */

interface Slot {
  key: string;
  title: string;
  start: number;
  end: number;
  kind: 'event' | 'matter';
}

const HOUR = 3_600_000;

export function overlapping(slots: Slot[]): Array<[Slot, Slot]> {
  const sorted = [...slots].sort((a, b) => a.start - b.start);
  const out: Array<[Slot, Slot]> = [];
  for (const [i, a] of sorted.entries()) {
    for (const b of sorted.slice(i + 1)) {
      if (b.start >= a.end) break;
      if (a.kind === 'matter' && b.kind === 'matter') continue;
      out.push([a, b]);
    }
  }
  return out;
}

export class ConflictWatcher {
  constructor(
    private readonly deps: { store: Store; now?: () => Date },
    private readonly timezone: string,
  ) {}

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 检查一个成员未来 7 天的冲突，返回新生成的推送数。 */
  scan(scope: Scope): number {
    const { store } = this.deps;
    const now = this.now();
    const to = localDayRange(now, this.timezone, 7).end;
    const slots: Slot[] = [];
    for (const e of store.calendar.list(scope, now, to)) {
      if (e.allDay) continue;
      const start = Date.parse(e.startAt);
      const end = Date.parse(e.endAt);
      if (!Number.isFinite(start) || !Number.isFinite(end)) continue;
      slots.push({
        key: `e:${e.eventId}`,
        title: e.title || '日程',
        start,
        end: Math.max(end, start + 15 * 60_000),
        kind: 'event',
      });
    }
    for (const m of store.matters.list(scope, { status: 'open' })) {
      if (!m.dueAt || (m.kind !== 'appointment' && m.kind !== 'trip')) continue;
      const t = Date.parse(m.dueAt);
      if (t < now.getTime() || t > to.getTime()) continue;
      slots.push({
        key: `m:${m.id}`,
        title: m.title,
        start: t - HOUR,
        end: t + HOUR,
        kind: 'matter',
      });
    }

    let created = 0;
    if (store.feedback.mutedCategories(scope).includes('calendar.conflict')) return 0;
    for (const [a, b] of overlapping(slots)) {
      const key = `conflict:${[a.key, b.key].sort().join('|')}:${a.start}:${b.start}`;
      const when = formatLocal(new Date(Math.max(a.start, b.start)), this.timezone).slice(5, 16);
      // 冲突发生前一天傍晚提醒；已经不到一天时立即提醒
      const first = Math.min(a.start, b.start);
      const notBefore = new Date(Math.max(now.getTime(), first - 18 * HOUR));
      const nudge = store.nudges.create(scope, {
        // 用 dedupeKey 去重（与事务无关的推送），同一对冲突只生成一次
        matterId: null,
        dedupeKey: key,
        category: 'calendar.conflict',
        tier: 'moment',
        title: `时间冲突：${when}`,
        body: `「${a.title}」和「${b.title}」时间重叠了，要不要调整一个？`,
        actions: [
          Action.ask(
            '帮我想想怎么调',
            `「${a.title}」和「${b.title}」在 ${when} 冲突了，帮我看看怎么安排`,
          ),
        ],
        notBefore,
        expiresAt: new Date(first),
        attempt: 1,
      });
      if (nudge) created++;
    }
    return created;
  }
}
