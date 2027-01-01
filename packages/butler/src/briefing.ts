import { formatLocal, localDayRange } from '@hearth/core';
import type { Matter, Nudge, NudgeAction, Scope, Store } from '@hearth/store';
import { describeCounts } from '@hearth/store';

export interface BriefingItem {
  id: string;
  kind: string;
  title: string;
  detail: string | null;
  /** 为什么此刻提到它（例如“今天到期”），用于界面上的小标签 */
  why: string | null;
  dueAt: string | null;
  urgent: boolean;
  actions: NudgeAction[];
  nudgeId: string | null;
  category: string | null;
  /** 步骤清单（V6）；没有步骤时为空数组 */
  steps: Array<{ title: string; done: boolean }>;
}

export interface Briefing {
  generatedAt: string;
  /** 一句话概要，例如“今天有 3 件事，其中 1 件今天到期” */
  headline: string;
  items: BriefingItem[];
  spending: {
    weekOut: number;
    /** 与过去 4 周平均相比的变化（-0.2 表示少了 20%）；数据不足时为 null */
    weekVsAvg: number | null;
    topCategory: string | null;
    monthOut: number;
  } | null;
  /** 昨天管家做了什么（“昨天帮你记了 5 笔账、跟进了 2 件新的事”）；没有动作时为 null */
  yesterday: { count: number; summary: string } | null;
  /** 今天剩余的日程（手机日历同步）；没有同步日历时为空数组 */
  agenda: Array<{
    title: string;
    location: string | null;
    startAt: string;
    endAt: string;
    allDay: boolean;
  }>;
}

/**
 * 简报（确定性生成，不依赖模型）：
 * 进行中的事务按紧急程度排序，每条带着可以直接执行的动作；再附上本周支出概况。
 * 没内容时不硬凑。
 */
export function buildBriefing(
  store: Store,
  scope: Scope,
  timezone: string,
  now = new Date(),
  /** 给某件事务追加一句提示（例如「有剧本：交物业费」）。不传则行为与以前一致。 */
  hints?: (matter: Matter) => string | undefined,
): Briefing {
  const today = localDayRange(now, timezone);
  const tomorrow = localDayRange(now, timezone, 1);
  const active = store.nudges.active(scope, now, 50);
  const nudgeByMatter = new Map<string, Nudge>();
  for (const n of active)
    if (n.matterId && !nudgeByMatter.has(n.matterId)) nudgeByMatter.set(n.matterId, n);

  const matters = store.matters.list(scope, { status: 'open', limit: 50 });
  const items: BriefingItem[] = matters
    .map((m) => toItem(m, nudgeByMatter.get(m.id), now, today, tomorrow, timezone, hints))
    .filter((i): i is BriefingItem => i !== null)
    .sort(
      (a, b) =>
        Number(b.urgent) - Number(a.urgent) || (a.dueAt ?? '9').localeCompare(b.dueAt ?? '9'),
    );

  const urgent = items.filter((i) => i.urgent).length;
  const headline =
    items.length === 0
      ? '今天没有需要操心的事'
      : urgent > 0
        ? `有 ${items.length} 件事，其中 ${urgent} 件需要今天处理`
        : `有 ${items.length} 件事在跟进`;

  const y = localDayRange(now, timezone, -1);
  const counts = store.journal.counts(scope, y.start, y.end);
  const ySummary = describeCounts(counts);
  const yCount = Object.entries(counts)
    .filter(([k]) => k !== 'nudge.sent')
    .reduce((s, [, n]) => s + (n ?? 0), 0);

  return {
    generatedAt: now.toISOString(),
    headline,
    items,
    spending: spending(store, scope, timezone, now),
    yesterday: ySummary ? { count: yCount, summary: `昨天帮你${ySummary}` } : null,
    // 今天剩下的日程（来自手机日历镜像）
    agenda: store.calendar
      .list(scope, now, today.end)
      .slice(0, 8)
      .map((e) => ({
        title: e.title,
        location: e.location,
        startAt: e.startAt,
        endAt: e.endAt,
        allDay: e.allDay,
      })),
  };
}

/** 把外部提示并到 detail 末尾；没提示时原样返回（保证不传 hints 时逐字节不变）。 */
function joinDetail(detail: string | null, hint: string | undefined): string | null {
  if (!hint) return detail;
  return detail ? `${detail}\n${hint}` : hint;
}

function toItem(
  m: Matter,
  nudge: Nudge | undefined,
  now: Date,
  today: { start: Date; end: Date },
  tomorrow: { start: Date; end: Date },
  tz: string,
  hints?: (matter: Matter) => string | undefined,
): BriefingItem | null {
  const due = m.dueAt ? new Date(m.dueAt) : null;
  let why: string | null = null;
  let urgent = false;
  if (due) {
    if (due < now) {
      why = '已过期';
      urgent = true;
    } else if (due < today.end) {
      why = `今天 ${formatLocal(due, tz).slice(11, 16)}`;
      urgent = true;
    } else if (due < tomorrow.end) {
      why = `明天 ${formatLocal(due, tz).slice(11, 16)}`;
    } else {
      why = formatLocal(due, tz).slice(5, 10).replace('-', '月') + '日';
    }
  }
  if (m.kind === 'parcel') {
    why = '待取件';
    urgent = true;
  }
  // 只展示有期限或待取的事务；太远的（超过 14 天）不进简报
  if (due && due.getTime() - now.getTime() > 14 * 86_400_000) return null;
  return {
    id: m.id,
    kind: m.kind,
    title: m.title,
    detail: joinDetail(m.detail, hints?.(m)),
    why,
    dueAt: m.dueAt,
    urgent,
    actions: nudge?.actions ?? [{ type: 'matter_done', label: '完成', matterId: m.id }],
    nudgeId: nudge?.id ?? null,
    category: nudge?.category ?? null,
    steps: matterSteps(m),
  };
}

/** 事务的步骤清单（fields.steps，V6）。 */
export function matterSteps(m: {
  fields: Record<string, unknown>;
}): Array<{ title: string; done: boolean }> {
  const raw = m.fields['steps'];
  if (!Array.isArray(raw)) return [];
  return raw
    .filter(
      (s): s is { title: string; done?: boolean } =>
        typeof s === 'object' && s !== null && typeof (s as { title?: unknown }).title === 'string',
    )
    .map((s) => ({ title: s.title, done: s.done === true }));
}

function spending(store: Store, scope: Scope, tz: string, now: Date): Briefing['spending'] {
  const DAY = 86_400_000;
  // 区间右端取“今天结束”，包含此刻刚记下的账
  const todayEnd = localDayRange(now, tz).end;
  const weekStart = new Date(localDayRange(now, tz).start.getTime() - 6 * DAY);
  const week = store.finance.summary(scope, weekStart, todayEnd);
  const past = store.finance.summary(scope, new Date(weekStart.getTime() - 28 * DAY), weekStart);
  const monthStart = localDayRange(
    new Date(now.getTime() - (Number(formatLocal(now, tz).slice(8, 10)) - 1) * DAY),
    tz,
  ).start;
  const month = store.finance.summary(scope, monthStart, todayEnd);
  if (week.totalOut === 0 && month.totalOut === 0) return null;
  const avg = past.totalOut / 4;
  return {
    weekOut: week.totalOut,
    weekVsAvg: avg > 0 ? Math.round(((week.totalOut - avg) / avg) * 100) / 100 : null,
    topCategory: week.byCategory[0]?.category ?? null,
    monthOut: month.totalOut,
  };
}
