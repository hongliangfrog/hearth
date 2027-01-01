import { describe, expect, it } from 'vitest';
import { formatLocal, localDayRange, nextOccurrence, parseUserTime } from '../src/time.js';

const SH = 'Asia/Shanghai';
const NY = 'America/New_York';

describe('parseUserTime', () => {
  it('本地时间按家庭时区解释', () => {
    expect(parseUserTime('2026-10-01 09:00', SH).toISOString()).toBe('2026-10-01T01:00:00.000Z');
    expect(parseUserTime('2026-10-01T09:30', SH).toISOString()).toBe('2026-10-01T01:30:00.000Z');
  });

  it('只有日期时默认 09:00', () => {
    expect(parseUserTime('2026-10-01', SH).toISOString()).toBe('2026-10-01T01:00:00.000Z');
  });

  it('带偏移的 ISO 直接解析', () => {
    expect(parseUserTime('2026-10-01T09:00:00Z', SH).toISOString()).toBe(
      '2026-10-01T09:00:00.000Z',
    );
    expect(parseUserTime('2026-10-01T09:00:00+08:00', NY).toISOString()).toBe(
      '2026-10-01T01:00:00.000Z',
    );
  });

  it('夏令时：纽约夏季 UTC-4，冬季 UTC-5', () => {
    expect(parseUserTime('2026-07-01 09:00', NY).toISOString()).toBe('2026-07-01T13:00:00.000Z');
    expect(parseUserTime('2026-12-01 09:00', NY).toISOString()).toBe('2026-12-01T14:00:00.000Z');
  });

  it('非法输入报错', () => {
    expect(() => parseUserTime('明天', SH)).toThrow(/无法识别/);
    expect(() => parseUserTime('2026-13-01', SH)).toThrow();
    expect(() => parseUserTime('2026-10-01 25:00', SH)).toThrow();
  });
});

describe('formatLocal / localDayRange', () => {
  it('格式化为家庭时区', () => {
    expect(formatLocal(new Date('2026-10-01T01:00:00Z'), SH)).toBe('2026-10-01 09:00（周四）');
  });

  it('今天的起止', () => {
    const { start, end, label } = localDayRange(new Date('2026-09-30T20:00:00Z'), SH);
    expect(label).toBe('2026-10-01');
    expect(start.toISOString()).toBe('2026-09-30T16:00:00.000Z');
    expect(end.toISOString()).toBe('2026-10-01T16:00:00.000Z');
  });

  it('跨月的“明天”', () => {
    expect(localDayRange(new Date('2026-10-31T04:00:00Z'), SH, 1).label).toBe('2026-11-01');
  });
});

describe('nextOccurrence', () => {
  const due = new Date('2026-01-31T01:00:00Z'); // 上海 1 月 31 日 09:00

  it('不重复返回 null', () => {
    expect(nextOccurrence(due, 'none', due, SH)).toBeNull();
  });

  it('每天', () => {
    expect(nextOccurrence(due, 'daily', due, SH)?.toISOString()).toBe('2026-02-01T01:00:00.000Z');
  });

  it('每周', () => {
    expect(nextOccurrence(due, 'weekly', due, SH)?.toISOString()).toBe('2026-02-07T01:00:00.000Z');
  });

  it('每月：小月取当月最后一天，之后回到 31 日', () => {
    expect(nextOccurrence(due, 'monthly', due, SH)?.toISOString()).toBe('2026-02-28T01:00:00.000Z');
    expect(
      nextOccurrence(due, 'monthly', new Date('2026-02-28T02:00:00Z'), SH)?.toISOString(),
    ).toBe('2026-03-31T01:00:00.000Z');
  });

  it('每年：2 月 29 日在平年取 2 月 28 日', () => {
    const leap = new Date('2028-02-29T01:00:00Z');
    expect(nextOccurrence(leap, 'yearly', leap, SH)?.toISOString()).toBe(
      '2029-02-28T01:00:00.000Z',
    );
  });

  it('错过多个周期时跳到下一个未来时间点（只补发一次）', () => {
    const now = new Date('2026-02-10T12:00:00Z');
    expect(nextOccurrence(due, 'daily', now, SH)?.toISOString()).toBe('2026-02-11T01:00:00.000Z');
  });
});
