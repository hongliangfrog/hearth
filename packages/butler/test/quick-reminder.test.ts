import { formatLocal } from '@hearth/core';
import { describe, expect, it } from 'vitest';
import { cnNumber, parseQuickReminder } from '../src/quick-reminder.js';

const TZ = 'Asia/Shanghai';
// 2026-10-01（周四）10:00 北京时间
const NOW = new Date('2026-10-01T02:00:00Z');
const local = (d: Date) => formatLocal(d, TZ).slice(0, 16);
const parse = (t: string) => parseQuickReminder(t, NOW, TZ);

describe('cnNumber', () => {
  it('中文数字', () => {
    expect(cnNumber('八')).toBe(8);
    expect(cnNumber('十')).toBe(10);
    expect(cnNumber('十二')).toBe(12);
    expect(cnNumber('二十五')).toBe(25);
    expect(cnNumber('两')).toBe(2);
    expect(cnNumber('15')).toBe(15);
  });
});

describe('parseQuickReminder', () => {
  it('明早 8 点', () => {
    const r = parse('明早8点提醒我交研学费');
    expect(r?.title).toBe('交研学费');
    expect(local(r!.dueAt)).toBe('2026-10-02 08:00');
    expect(r?.repeat).toBe('none');
  });

  it('相对时间', () => {
    const r = parse('半小时后叫我关火');
    expect(r?.title).toBe('关火');
    expect(r!.dueAt.getTime() - NOW.getTime()).toBe(30 * 60_000);
    expect(parse('提醒我20分钟后收衣服')?.dueAt.getTime()).toBe(NOW.getTime() + 20 * 60_000);
  });

  it('每周重复', () => {
    const r = parse('每周五晚上7点提醒倒垃圾');
    expect(r?.title).toBe('倒垃圾');
    expect(r?.repeat).toBe('weekly');
    expect(local(r!.dueAt)).toBe('2026-10-02 19:00');
  });

  it('下午三点半', () => {
    expect(local(parse('下午三点半提醒我开会')!.dueAt)).toBe('2026-10-01 15:30');
  });

  it('语气词不进标题', () => {
    // 「帮我」这种礼貌用语不能跟着提醒一起进列表（手机端 QuickReminderParserTest 同一断言）。
    // 后面的「去开会」会再被^(要|去|…) 剥一层 —— 这条规则本来就与服务端一致，不改。
    const r = parse('记得帮我下午三点半去开会');
    expect(r?.title).toBe('开会');
    expect(local(r!.dueAt)).toBe('2026-10-01 15:30');
    // 只剥语气词、不带方位词的情形：标题就是「取快递」
    expect(parse('记得帮我下午三点半取快递')?.title).toBe('取快递');
  });

  it('已过去的月日顺延到明年', () => {
    // 现在 10 月 1 日，说「9月20号」指的是下一个 9 月 20 日；没给时刻就默认早上 9 点
    const r = parse('9月20号提醒我交房租');
    expect(r?.title).toBe('交房租');
    expect(local(r!.dueAt)).toBe('2027-09-20 09:00');
  });

  it('今天已过的时刻顺延到明天', () => {
    expect(local(parse('9点提醒我吃药')!.dueAt)).toBe('2026-10-02 09:00');
  });

  it('下周一与日期', () => {
    expect(local(parse('下周一提醒我交材料')!.dueAt)).toBe('2026-10-05 09:00');
    expect(local(parse('10月8号下午提醒我续保')!.dueAt)).toBe('2026-10-08 15:00');
    expect(local(parse('15号提醒我还房贷')!.dueAt)).toBe('2026-10-15 09:00');
  });

  it('每月重复', () => {
    const r = parse('每月5号提醒我交物业费');
    expect(r?.repeat).toBe('monthly');
    expect(local(r!.dueAt)).toBe('2026-10-05 09:00');
    // 本月已过的日子顺延到下月
    expect(local(parseQuickReminder('每月1号早上7点提醒我交房租', NOW, TZ)!.dueAt)).toBe(
      '2026-11-01 07:00',
    );
  });

  it('没有触发词或时间时不处理', () => {
    expect(parse('周五前交研学费 380')).toBeUndefined();
    expect(parse('提醒我买牛奶')).toBeUndefined();
  });
});
