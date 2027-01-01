import { formatLocal, localDayRange } from '@hearth/core';
import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import type { CalendarEvent } from '@hearth/store';
import { z } from 'zod';
import { defineTool } from '../tool.js';

/*
 * 日历（docs/PRODUCT_BACKLOG.md 3A.1）：手机只读同步上来的系统日历。
 * 管家据此回答“这周有什么安排”，并主动指出时间冲突（日程之间、日程与有期限的事务之间）。
 */

export interface Busy {
  title: string;
  start: number;
  end: number;
  kind: 'event' | 'matter';
}

/** 找出时间重叠的两两组合（全天日程不参与冲突判断）。 */
export function findConflicts(items: Busy[]): Array<[Busy, Busy]> {
  const sorted = [...items].sort((a, b) => a.start - b.start);
  const out: Array<[Busy, Busy]> = [];
  for (const [i, a] of sorted.entries()) {
    for (const b of sorted.slice(i + 1)) {
      if (b.start >= a.end) break;
      // 两件事务之间不算冲突（它们只是期限，不占用时间段）
      if (a.kind === 'matter' && b.kind === 'matter') continue;
      out.push([a, b]);
    }
  }
  return out;
}

export function eventToBusy(e: CalendarEvent): Busy | undefined {
  if (e.allDay) return undefined;
  const start = Date.parse(e.startAt);
  const end = Date.parse(e.endAt);
  if (!Number.isFinite(start) || !Number.isFinite(end)) return undefined;
  return {
    title: e.title || '（无标题）',
    start,
    end: Math.max(end, start + 60_000),
    kind: 'event',
  };
}

export const calendarQuery = defineTool({
  name: 'calendar_query',
  title: '查看日程',
  description:
    '查看主人手机日历里的安排（只读），并自动指出时间冲突。' +
    '用户问“明天 / 这周有什么安排”“周六下午有空吗”“这个时间和别的事冲突吗”时调用。' +
    '管家不能修改手机日历；需要加日程时建提醒或事务。',
  domain: 'calendar',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    offsetDays: z
      .number()
      .int()
      .min(-7)
      .max(60)
      .optional()
      .describe('从哪天开始：0 今天（默认），1 明天，-1 昨天'),
    days: z.number().int().min(1).max(31).optional().describe('看几天，默认 1'),
  },
  run(args, ctx) {
    const offset = args.offsetDays ?? 0;
    const days = args.days ?? 1;
    const scope = { householdId: ctx.householdId, memberId: ctx.memberId };
    const now = ctx.now();
    const from = localDayRange(now, ctx.timezone, offset).start;
    const to = localDayRange(now, ctx.timezone, offset + days - 1).end;
    const events = ctx.store.calendar.list(scope, from, to);

    // 有期限的进行中事务（预约、行程）也占用时间：按期限前后 1 小时计
    const matters = ctx.store.matters
      .list(scope, { status: 'open' })
      .filter((m) => m.dueAt && (m.kind === 'appointment' || m.kind === 'trip'))
      .map((m) => {
        const t = Date.parse(m.dueAt ?? '');
        return {
          title: m.title,
          start: t - 3_600_000,
          end: t + 3_600_000,
          kind: 'matter' as const,
        };
      })
      .filter((b) => b.end > from.getTime() && b.start < to.getTime());

    const fmt = (ms: number) => formatLocal(new Date(ms), ctx.timezone).slice(5, 16);
    const lines = [PRIVATE_DATA_MARKER];
    if (events.length === 0) {
      lines.push(
        ctx.store.calendar.list(
          scope,
          new Date(now.getTime() - 30 * 86_400_000),
          new Date(now.getTime() + 30 * 86_400_000),
        ).length === 0
          ? '手机日历还没有同步上来（可能没授权日历权限）。可以请主人在 App 的“信息来源”里允许读取日历。'
          : '这段时间日历里没有安排。',
      );
    } else {
      for (const e of events) {
        const where = e.location ? ` @${e.location}` : '';
        lines.push(
          e.allDay
            ? `- ${formatLocal(new Date(e.startAt), ctx.timezone).slice(5, 10)} 全天 ${e.title}${where}`
            : `- ${fmt(Date.parse(e.startAt))}–${formatLocal(new Date(e.endAt), ctx.timezone).slice(11, 16)} ${e.title}${where}`,
        );
      }
    }
    const busy = [...events.map(eventToBusy).filter((b): b is Busy => b !== undefined), ...matters];
    const conflicts = findConflicts(busy);
    if (conflicts.length > 0) {
      lines.push('时间冲突：');
      for (const [a, b] of conflicts.slice(0, 10))
        lines.push(`- ${a.title}（${fmt(a.start)}）与 ${b.title}（${fmt(b.start)}）重叠`);
    }
    return { text: lines.join('\n'), data: { events, conflicts: conflicts.length } };
  },
});
