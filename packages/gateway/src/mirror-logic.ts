/*
 * 提醒双保险（需求 15）的纯逻辑：手机本机闹钟（镜像）+ 服务端推送，谁先到谁响，另一个去重。
 *
 * 去重键（两端必须一致，Kotlin 端 AlarmKeys 用同样的规则）：
 *   提醒：rem:<reminderId>:<dueAt 的 UTC 毫秒>   —— 带时间是因为重复提醒每次到点是一次新的触发
 *   截止：mat:<matterId>:<stage>                  —— stage ∈ 7d / 3d / 1d / due
 *
 * 漏发检测（需求 15.5）：到期 5 分钟后，既没有镜像触发记录、也没有服务端推送记录，就记一次"漏发"，
 * 下次启动补发并计入诊断页。
 */

export const MISS_GRACE_MS = 5 * 60_000;

export function reminderKey(reminderId: string, dueAtIso: string): string {
  const ms = Date.parse(dueAtIso);
  return `rem:${reminderId}:${Number.isNaN(ms) ? dueAtIso : ms}`;
}

export function deadlineKey(matterId: string, stage: string): string {
  return `mat:${matterId}:${stage}`;
}

export interface MirrorItem {
  key: string;
  kind: 'reminder' | 'deadline';
  id: string;
  title: string;
  /** 触发时刻（UTC ISO） */
  at: string;
  /** 截止节点（仅 deadline） */
  stage?: string;
  /** 重复提醒的规则，手机可以据此在触发后自己排下一次 */
  repeat?: string;
  body?: string;
}

const DAY = 86_400_000;
const STAGES: ReadonlyArray<{ stage: string; lead: number; label: string }> = [
  { stage: '7d', lead: 7 * DAY, label: '还剩 7 天' },
  { stage: '3d', lead: 3 * DAY, label: '还剩 3 天' },
  { stage: '1d', lead: 1 * DAY, label: '还剩 1 天' },
  { stage: 'due', lead: 0, label: '已到截止' },
];

/** 事务的截止节点在未来的那几个触发时刻（已过去的不再排）。 */
export function deadlineItems(
  matter: { id: string; title: string; deadlineAt: string | null },
  now: Date,
): MirrorItem[] {
  if (!matter.deadlineAt) return [];
  const dl = Date.parse(matter.deadlineAt);
  if (Number.isNaN(dl)) return [];
  const out: MirrorItem[] = [];
  for (const s of STAGES) {
    const at = dl - s.lead;
    if (at <= now.getTime()) continue;
    out.push({
      key: deadlineKey(matter.id, s.stage),
      kind: 'deadline',
      id: matter.id,
      title: `${s.label}：${matter.title}`,
      at: new Date(at).toISOString(),
      stage: s.stage,
    });
  }
  return out;
}

export function reminderItem(r: { id: string; title: string; dueAt: string; repeat: string; note: string | null }): MirrorItem {
  return {
    key: reminderKey(r.id, r.dueAt),
    kind: 'reminder',
    id: r.id,
    title: r.title,
    at: r.dueAt,
    repeat: r.repeat,
    ...(r.note ? { body: r.note } : {}),
  };
}

/** 合并、按时间排序、最多 limit 条（手机系统对闹钟数量有限制，近的优先）。 */
export function buildMirror(
  reminders: Array<Parameters<typeof reminderItem>[0]>,
  matters: Array<{ id: string; title: string; deadlineAt: string | null }>,
  now: Date,
  limit = 60,
): MirrorItem[] {
  const items = [
    ...reminders.filter((r) => Date.parse(r.dueAt) > now.getTime() - MISS_GRACE_MS).map(reminderItem),
    ...matters.flatMap((m) => deadlineItems(m, now)),
  ];
  const seen = new Set<string>();
  return items
    .filter((i) => (seen.has(i.key) ? false : (seen.add(i.key), true)))
    .sort((a, b) => a.at.localeCompare(b.at))
    .slice(0, limit);
}

export interface FireReport {
  key: string;
  dueAt: string;
  firedAt: string;
  source: 'mirror' | 'backfill';
}

/**
 * 找出漏发：到期已超过宽限、既没有镜像触发也没有服务端推送的条目。
 * fired 是已知的触发记录键集合（mirror + server 合并）。
 */
export function detectMisses(
  due: Array<{ key: string; at: string }>,
  fired: ReadonlySet<string>,
  now: Date,
  grace = MISS_GRACE_MS,
): Array<{ key: string; at: string }> {
  return due.filter((d) => {
    const t = Date.parse(d.at);
    return !Number.isNaN(t) && now.getTime() - t > grace && !fired.has(d.key);
  });
}
