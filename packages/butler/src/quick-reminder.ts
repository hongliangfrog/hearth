import type { Repeat } from '@hearth/core';
import { fromLocalParts, toLocalParts } from '@hearth/core';

/**
 * 一句话建提醒（docs/iterations/R003.md）：纯规则解析中文时间，不依赖模型。
 * 只在出现“提醒 / 叫我 / 记得 / 别忘了”等触发词且能解析出时间时返回结果，否则返回 undefined。
 */
export interface QuickReminder {
  title: string;
  dueAt: Date;
  repeat: Repeat;
}

const TRIGGER = /(提醒我|提醒一下|提醒|叫我|喊我|记得|别忘了|不要忘了)/;

const CN_DIGIT: Record<string, number> = {
  零: 0,
  〇: 0,
  一: 1,
  二: 2,
  两: 2,
  三: 3,
  四: 4,
  五: 5,
  六: 6,
  七: 7,
  八: 8,
  九: 9,
};

/** “十二”“二十五”“3”“两” → 数字；无法识别返回 NaN。 */
export function cnNumber(s: string): number {
  if (/^\d+$/.test(s)) return Number(s);
  if (s === '十') return 10;
  const m = /^([一二两三四五六七八九])?十([一二三四五六七八九])?$/.exec(s);
  if (m) return (m[1] ? (CN_DIGIT[m[1]] ?? 0) : 1) * 10 + (m[2] ? (CN_DIGIT[m[2]] ?? 0) : 0);
  if (s.length === 1 && s in CN_DIGIT) return CN_DIGIT[s] ?? NaN;
  return NaN;
}

const NUM = '(\\d{1,2}|[零〇一二两三四五六七八九十]{1,3})';
const WEEKDAY: Record<string, number> = { 一: 1, 二: 2, 三: 3, 四: 4, 五: 5, 六: 6, 日: 7, 天: 7 };

interface Local {
  year: number;
  month: number;
  day: number;
}

function addDays(d: Local, n: number): Local {
  const t = new Date(Date.UTC(d.year, d.month - 1, d.day + n));
  return { year: t.getUTCFullYear(), month: t.getUTCMonth() + 1, day: t.getUTCDate() };
}

/** ISO 星期：周一 = 1 … 周日 = 7 */
function isoWeekday(d: Local): number {
  const w = new Date(Date.UTC(d.year, d.month - 1, d.day)).getUTCDay();
  return w === 0 ? 7 : w;
}

export function parseQuickReminder(
  text: string,
  now: Date,
  timeZone: string,
): QuickReminder | undefined {
  const raw = text
    .replace(/\s+/g, ' ')
    .replace(/(\d)\s+(?=[点时分号日月:：]|个|小时|分钟)/g, '$1')
    .replace(/([点月])\s+(?=\d)/g, '$1')
    .trim();
  if (!TRIGGER.test(raw) || raw.length > 200) return undefined;

  let rest = raw;
  const cut = (re: RegExp): RegExpExecArray | null => {
    const m = re.exec(rest);
    if (m) rest = rest.slice(0, m.index) + ' ' + rest.slice(m.index + m[0].length);
    return m;
  };

  const nowL = toLocalParts(now, timeZone);
  const today: Local = { year: nowL.year, month: nowL.month, day: nowL.day };

  // ---- 相对时间：N 分钟后 / N 小时后 / 半小时后 ----
  const rel = cut(new RegExp(`(半|${NUM}个?半?)(分钟|分|小时|个小时|钟头|个钟头)(之后|以后|后)`));
  if (rel) {
    const unitIsHour = /时|钟头/.test(rel[3] ?? '');
    let n = rel[1] === '半' ? 0.5 : cnNumber((rel[2] ?? '').replace(/个|半/g, ''));
    if (rel[1] !== '半' && /半/.test(rel[1] ?? '')) n += 0.5;
    if (!Number.isFinite(n) || n <= 0) return undefined;
    const ms = n * (unitIsHour ? 3_600_000 : 60_000);
    const title = cleanTitle(rest);
    if (!title) return undefined;
    return { title, dueAt: new Date(now.getTime() + ms), repeat: 'none' };
  }

  // ---- 重复 ----
  let repeat: Repeat = 'none';
  let date: Local | undefined;
  let weekdayTarget: number | undefined;
  let monthDay: number | undefined;

  if (cut(/每天|每日|天天/)) repeat = 'daily';
  const everyWeek = cut(/每(?:个)?(?:周|星期|礼拜)([一二三四五六日天])/);
  if (everyWeek) {
    repeat = 'weekly';
    weekdayTarget = WEEKDAY[everyWeek[1] ?? ''];
  }
  const everyMonth = cut(new RegExp(`每(?:个)?月${NUM}(?:号|日)`));
  if (everyMonth) {
    repeat = 'monthly';
    monthDay = cnNumber(everyMonth[1] ?? '');
  }
  if (cut(/每年/)) repeat = 'yearly';

  // ---- 日期 ----
  let period: 'morning' | 'noon' | 'afternoon' | 'evening' | undefined;
  const combo = cut(/(今晚|明早|明晚|今早)/);
  if (combo) {
    const w = combo[1] ?? '';
    date = w.startsWith('明') ? addDays(today, 1) : today;
    period = w.endsWith('早') ? 'morning' : 'evening';
  }
  const dayWord = cut(/(大后天|后天|明天|今天)/);
  if (dayWord) {
    const offsets: Record<string, number> = { 今天: 0, 明天: 1, 后天: 2, 大后天: 3 };
    date = addDays(today, offsets[dayWord[1] ?? '今天'] ?? 0);
  }
  const week = cut(/(下下|下个?|这个?|本)?(?:周|星期|礼拜)([一二三四五六日天])/);
  if (week && weekdayTarget === undefined) {
    const target = WEEKDAY[week[2] ?? ''] ?? 1;
    const cur = isoWeekday(today);
    const prefix = week[1] ?? '';
    let diff = target - cur;
    if (prefix.startsWith('下下')) diff += 14;
    else if (prefix.startsWith('下')) diff += 7;
    else if (diff < 0) diff += 7; // “周五”：本周已过则下周
    date = addDays(today, diff);
  }
  const md = cut(new RegExp(`${NUM}月${NUM}(?:号|日)`));
  if (md) {
    const month = cnNumber(md[1] ?? '');
    const day = cnNumber(md[2] ?? '');
    if (month >= 1 && month <= 12 && day >= 1 && day <= 31) {
      let year = today.year;
      if (month < today.month || (month === today.month && day < today.day)) year++;
      date = { year, month, day };
    }
  } else if (monthDay === undefined) {
    const dOnly = cut(new RegExp(`${NUM}(?:号|日)(?!子)`));
    if (dOnly) {
      const day = cnNumber(dOnly[1] ?? '');
      if (day >= 1 && day <= 31) {
        let month = today.month;
        let year = today.year;
        if (day < today.day) {
          month++;
          if (month > 12) {
            month = 1;
            year++;
          }
        }
        date = { year, month, day };
      }
    }
  }

  // ---- 时段与时刻 ----
  const p = cut(/(早上|早晨|清早|上午|中午|下午|傍晚|晚上|夜里|凌晨)/);
  if (p) {
    const w = p[1] ?? '';
    period = /早|上午|凌晨/.test(w)
      ? 'morning'
      : w === '中午'
        ? 'noon'
        : w === '下午'
          ? 'afternoon'
          : 'evening';
    if (w === '凌晨') period = undefined;
  }
  let hour: number | undefined;
  let minute = 0;
  const colon = cut(/(\d{1,2})[:：](\d{2})/);
  if (colon) {
    hour = Number(colon[1]);
    minute = Number(colon[2]);
  } else {
    const hm = cut(new RegExp(`${NUM}(?:点|时)(半|一刻|三刻|${NUM}分?)?`));
    if (hm) {
      hour = cnNumber(hm[1] ?? '');
      const tail = hm[2];
      if (tail === '半') minute = 30;
      else if (tail === '一刻') minute = 15;
      else if (tail === '三刻') minute = 45;
      else if (tail) minute = cnNumber(hm[3] ?? tail.replace('分', ''));
    }
  }
  if (hour !== undefined) {
    if (!Number.isFinite(hour) || hour > 24 || !Number.isFinite(minute) || minute > 59)
      return undefined;
    if ((period === 'afternoon' || period === 'evening') && hour < 12) hour += 12;
    if (period === 'noon' && hour < 11) hour += 12;
    if (hour === 24) hour = 0;
  } else if (period) {
    hour = { morning: 8, noon: 12, afternoon: 15, evening: 20 }[period];
  }

  const hasWhen = date !== undefined || hour !== undefined || repeat !== 'none';
  if (!hasWhen) return undefined;

  // 重复规则下推算首个日期
  if (!date) {
    if (weekdayTarget !== undefined) {
      date = addDays(today, (weekdayTarget - isoWeekday(today) + 7) % 7);
    } else if (monthDay !== undefined && monthDay >= 1 && monthDay <= 31) {
      date = { year: today.year, month: today.month, day: monthDay };
      if (monthDay < today.day) date = nextMonth(today, monthDay);
    } else {
      date = today;
    }
  }
  const h = hour ?? 9;
  let due = fromLocalParts({ ...date, hour: h, minute, second: 0 }, timeZone);
  // 已经过去：今天的时刻顺延到明天；重复规则顺延一个周期
  if (due.getTime() <= now.getTime()) {
    const step = repeat === 'weekly' ? 7 : repeat === 'monthly' || repeat === 'yearly' ? 0 : 1;
    if (step > 0 && (dayWord === null || dayWord[1] === '今天') && !md && !week) {
      due = fromLocalParts({ ...addDays(date, step), hour: h, minute, second: 0 }, timeZone);
    } else if (step === 0 && repeat === 'monthly') {
      due = fromLocalParts({ ...nextMonth(date, date.day), hour: h, minute, second: 0 }, timeZone);
    } else {
      return undefined; // 明确给了过去的日期，交给待办处理
    }
  }

  const title = cleanTitle(rest);
  if (!title) return undefined;
  return { title, dueAt: due, repeat };
}

function nextMonth(d: Local, day: number): Local {
  let month = d.month + 1;
  let year = d.year;
  if (month > 12) {
    month = 1;
    year++;
  }
  return { year, month, day };
}

/** 去掉触发词、语气词与多余标点，剩下的就是要做的事。 */
function cleanTitle(rest: string): string {
  return rest
    .replace(TRIGGER, ' ')
    .replace(/(的时候|时候)/g, ' ')
    .replace(/[，。,.!！~～]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    // 语气词放在「空白折叠 + trim」之后剥：cut() 摘掉时间词后必留一个前导空格，
    // 原来的 ^ 锚定写法在 trim 之前根本匹不到「帮我 去开会」，礼貌用语会跟标题一起进提醒。
    .replace(/^(请|帮我|麻烦|你)+\s*/, '')
    .replace(/^(要|去|该|得|在|的|把)\s*/, '')
    .replace(/(一下|哦|啊|呀|吧)$/, '')
    .trim()
    .slice(0, 60);
}
