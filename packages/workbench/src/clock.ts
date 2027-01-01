import { parseUserTime } from '@hearth/core';

/*
 * 假时钟（docs/R05_PLAN.md W5.1）。
 *
 * 评测台里所有时间都来自用例，不来自机器时钟：同一条用例今天跑和半年后跑，
 * 「明早八点」必须算出同一个 UTC 时刻，否则断言会随日期漂移。
 * 用例里写的时间一律是家庭时区的墙钟（`YYYY-MM-DD HH:mm`），换算复用 core 的
 * `parseUserTime`——工具内部解析模型给的时间用的也是它，两边口径一致。
 */

export const MINUTE_MS = 60_000;
export const HOUR_MS = 3_600_000;
export const DAY_MS = 86_400_000;

export class FakeClock {
  private current: Date;

  constructor(start: string | Date, readonly timezone: string) {
    this.current = typeof start === 'string' ? parseUserTime(start, timezone) : new Date(start.getTime());
  }

  /** 每次返回新对象：调用方改了也不会污染时钟。 */
  now(): Date {
    return new Date(this.current.getTime());
  }

  /** 往前推（用例里的"第二天早上"、错误恢复里的重试窗口）。 */
  advance(ms: number): Date {
    this.current = new Date(this.current.getTime() + ms);
    return this.now();
  }

  /** 用例断言里的墙钟串 → UTC 时刻。 */
  at(wallClock: string): Date {
    return parseUserTime(wallClock, this.timezone);
  }

  /** 断言里只写日期（不带时刻）时，比较到"天"就够了。 */
  sameInstant(iso: string | null | undefined, wallClock: string): boolean {
    if (!iso) return false;
    const a = new Date(iso).getTime();
    const b = this.at(wallClock).getTime();
    return Math.abs(a - b) < 1000;
  }
}
