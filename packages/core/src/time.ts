import { HearthError } from './errors.js';

/**
 * 时区工具（只依赖 Intl，不引入第三方库）。
 * 约定：数据库中所有时间都以 UTC ISO 8601 字符串存储；与用户交互时按家庭时区换算。
 */

interface LocalParts {
  year: number;
  month: number; // 1-12
  day: number;
  hour: number;
  minute: number;
  second: number;
}

const formatterCache = new Map<string, Intl.DateTimeFormat>();

function formatter(timeZone: string): Intl.DateTimeFormat {
  let f = formatterCache.get(timeZone);
  if (!f) {
    f = new Intl.DateTimeFormat('en-US', {
      timeZone,
      hourCycle: 'h23',
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
    });
    formatterCache.set(timeZone, f);
  }
  return f;
}

/** 把 UTC 时间点换算为指定时区的本地年月日时分秒。 */
export function toLocalParts(date: Date, timeZone: string): LocalParts {
  const parts: Record<string, number> = {};
  for (const p of formatter(timeZone).formatToParts(date)) {
    if (p.type !== 'literal') parts[p.type] = Number(p.value);
  }
  return {
    year: parts['year'] ?? 0,
    month: parts['month'] ?? 1,
    day: parts['day'] ?? 1,
    hour: parts['hour'] ?? 0,
    minute: parts['minute'] ?? 0,
    second: parts['second'] ?? 0,
  };
}

/** 指定时区在某一时刻相对 UTC 的偏移（毫秒）。 */
function offsetMs(date: Date, timeZone: string): number {
  const p = toLocalParts(date, timeZone);
  const asUtc = Date.UTC(p.year, p.month - 1, p.day, p.hour, p.minute, p.second);
  return asUtc - Math.floor(date.getTime() / 1000) * 1000;
}

/** 把指定时区的本地时间换算为 UTC 时间点（处理夏令时：按换算后时刻的偏移再校正一次）。 */
export function fromLocalParts(p: LocalParts, timeZone: string): Date {
  const guess = Date.UTC(p.year, p.month - 1, p.day, p.hour, p.minute, p.second);
  let result = guess - offsetMs(new Date(guess), timeZone);
  const corrected = guess - offsetMs(new Date(result), timeZone);
  if (corrected !== result) result = corrected;
  return new Date(result);
}

const LOCAL_RE = /^(\d{4})-(\d{2})-(\d{2})(?:[ T](\d{2}):(\d{2})(?::(\d{2}))?)?$/;
const HAS_OFFSET_RE = /(Z|[+-]\d{2}:?\d{2})$/i;

/**
 * 解析用户或模型给出的时间：
 * - 带时区偏移的 ISO 8601（如 `2026-10-01T09:00:00+08:00`）直接解析；
 * - 不带偏移的本地时间（如 `2026-10-01 09:00`、`2026-10-01`）按家庭时区解释，只有日期时取 09:00。
 */
export function parseUserTime(input: string, timeZone: string): Date {
  const text = input.trim();
  if (HAS_OFFSET_RE.test(text)) {
    const d = new Date(text);
    if (Number.isNaN(d.getTime())) throw invalidTime(input);
    return d;
  }
  const m = LOCAL_RE.exec(text);
  if (!m) throw invalidTime(input);
  const parts: LocalParts = {
    year: Number(m[1]),
    month: Number(m[2]),
    day: Number(m[3]),
    hour: m[4] === undefined ? 9 : Number(m[4]),
    minute: m[5] === undefined ? 0 : Number(m[5]),
    second: m[6] === undefined ? 0 : Number(m[6]),
  };
  if (
    parts.month < 1 ||
    parts.month > 12 ||
    parts.day < 1 ||
    parts.day > 31 ||
    parts.hour > 23 ||
    parts.minute > 59
  ) {
    throw invalidTime(input);
  }
  return fromLocalParts(parts, timeZone);
}

function invalidTime(input: string): HearthError {
  return new HearthError(
    'invalid_time',
    `无法识别的时间：${input}。请使用 YYYY-MM-DD HH:mm（按家庭时区）或带时区的 ISO 8601 格式`,
    400,
  );
}

/** 格式化为家庭时区的本地时间：`2026-10-01 09:00（周四）`。 */
export function formatLocal(date: Date, timeZone: string): string {
  const p = toLocalParts(date, timeZone);
  const weekday = new Intl.DateTimeFormat('zh-CN', { timeZone, weekday: 'short' }).format(date);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${p.year}-${pad(p.month)}-${pad(p.day)} ${pad(p.hour)}:${pad(p.minute)}（${weekday}）`;
}

/** 家庭时区中“某天”的起止 UTC 时间点，offsetDays=0 表示今天。 */
export function localDayRange(
  now: Date,
  timeZone: string,
  offsetDays = 0,
): { start: Date; end: Date; label: string } {
  const p = toLocalParts(now, timeZone);
  const start = fromLocalParts(
    { year: p.year, month: p.month, day: p.day + offsetDays, hour: 0, minute: 0, second: 0 },
    timeZone,
  );
  const end = fromLocalParts(
    { year: p.year, month: p.month, day: p.day + offsetDays + 1, hour: 0, minute: 0, second: 0 },
    timeZone,
  );
  const s = toLocalParts(start, timeZone);
  const pad = (n: number) => String(n).padStart(2, '0');
  return { start, end, label: `${s.year}-${pad(s.month)}-${pad(s.day)}` };
}

export type Repeat = 'none' | 'daily' | 'weekly' | 'monthly' | 'yearly';

export const REPEATS: readonly Repeat[] = ['none', 'daily', 'weekly', 'monthly', 'yearly'];

/**
 * 计算重复提醒的下一次时间（严格晚于 after）。按家庭时区的本地时间推进，
 * 例如“每月 31 日”在小月取当月最后一天。
 */
export function nextOccurrence(
  due: Date,
  repeat: Repeat,
  after: Date,
  timeZone: string,
): Date | null {
  if (repeat === 'none') return null;
  const base = toLocalParts(due, timeZone);
  let next = due;
  for (let i = 1; i <= 100_000 && next.getTime() <= after.getTime(); i++) {
    const p = { ...base };
    switch (repeat) {
      case 'daily':
        p.day += i;
        break;
      case 'weekly':
        p.day += 7 * i;
        break;
      case 'monthly': {
        const total = base.month - 1 + i;
        p.year = base.year + Math.floor(total / 12);
        p.month = (total % 12) + 1;
        p.day = Math.min(base.day, daysInMonth(p.year, p.month));
        break;
      }
      case 'yearly':
        p.year += i;
        p.day = Math.min(base.day, daysInMonth(p.year, p.month));
        break;
    }
    next = fromLocalParts(p, timeZone);
  }
  return next;
}

function daysInMonth(year: number, month: number): number {
  return new Date(Date.UTC(year, month, 0)).getUTCDate();
}

/** 校验 IANA 时区名是否有效。 */
export function assertTimeZone(timeZone: string): void {
  try {
    formatter(timeZone);
  } catch (err) {
    throw new HearthError('invalid_timezone', `无效的时区：${timeZone}`, 500, { cause: err });
  }
}
