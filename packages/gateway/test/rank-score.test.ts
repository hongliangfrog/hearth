/**
 * E4-02：统一排序与渠道分配（EVOLUTION_DESIGN §4.5）。纯函数，每条正例都配反例。
 * score = loss/5 × urgency × confidence ÷ interrupt × weight
 * 关键口径：mustPush（截止当天/前一天）永远走 push，**不受预算限制，也不占用预算**。
 */
import { describe, expect, it } from 'vitest';
import {
  DEFAULT_BUDGET,
  assignChannels,
  lossForDeadline,
  nextWeight,
  scoreOf,
  urgencyOf,
} from '../src/rank/score.js';
import type { Ranked } from '../src/rank/score.js';

const NOW = new Date('2026-10-11T00:00:00.000Z');
const hours = (h: number) => new Date(NOW.getTime() + h * 3_600_000).toISOString();

describe('urgencyOf', () => {
  it('没有截止时间的给基准 0.3', () => expect(urgencyOf(null, NOW)).toBe(0.3));
  it('反例：截止时间是垃圾字符串也回落到 0.3，不给 NaN', () => {
    expect(urgencyOf('明天下午', NOW)).toBe(0.3);
    expect(urgencyOf('', NOW)).toBe(0.3);
  });
  it('到点当天给满值 1，过去的时间同样钳到 1（漏掉的截止更得催）', () => {
    expect(urgencyOf(NOW.toISOString(), NOW)).toBe(1);
    expect(urgencyOf(hours(-48), NOW)).toBe(1);
  });
  it('一周（168 小时）后钳到下限 0.1', () => {
    expect(urgencyOf(hours(168), NOW)).toBe(0.1);
    expect(urgencyOf(hours(400), NOW)).toBe(0.1);
  });
  it('半周线性折半', () => expect(urgencyOf(hours(84), NOW)).toBe(0.5));
});

describe('scoreOf', () => {
  const base = { loss: 5, dueAt: null, confidence: 1, interrupt: 1 };
  it('满配（loss5 / 无截止 0.3 / 置信 1 / 权重 1）得 0.3', () => {
    expect(scoreOf(base, 1, NOW)).toBe(0.3);
  });
  it('截止当天的 loss5 满置信得 1', () => {
    expect(scoreOf({ ...base, dueAt: NOW.toISOString() }, 1, NOW)).toBe(1);
  });
  it('反例：同类别被主人标过“没用”（权重 0.2）后掉到预算线以下', () => {
    expect(scoreOf(base, 0.2, NOW)).toBe(0.06);
  });
  it('打扰成本按除数生效：interrupt 2 直接折半', () => {
    const s = { loss: 5, dueAt: NOW.toISOString(), confidence: 1, interrupt: 2 };
    expect(scoreOf(s, 1, NOW)).toBe(0.5);
  });
  it('反例：interrupt 小于 1 不会把分数抬上去（钳到 1）', () => {
    const s = { loss: 5, dueAt: NOW.toISOString(), confidence: 1, interrupt: 0.2 };
    expect(scoreOf(s, 1, NOW)).toBe(1);
  });
  it('结果保留 4 位小数，不出现浮点长尾', () => {
    const s = { loss: 3, dueAt: hours(30), confidence: 0.7, interrupt: 1 };
    expect(scoreOf(s, 1.3, NOW)).toBe(0.4485);
  });
});

const item = (id: string, score: number, mustPush = false, dueAt: string | null = null): Ranked => ({
  id,
  score,
  mustPush,
  dueAt,
});

describe('assignChannels', () => {
  it('mustPush 不受预算限制：推送额度已用满照样走 push', () => {
    const ch = assignChannels([item('a', 0.9, true)], DEFAULT_BUDGET, 5);
    expect(ch.get('a')).toBe('push');
  });
  it('mustPush 不占用预算：它之后满分队列仍能推满 5 条，第 6 条才掉到 today', () => {
    const ranked = [
      item('must', 0.99, true),
      ...['p1', 'p2', 'p3', 'p4', 'p5', 'p6'].map((id) => item(id, 0.8)),
    ];
    const ch = assignChannels(ranked, DEFAULT_BUDGET, 0);
    expect(ch.get('must')).toBe('push');
    expect(['p1', 'p2', 'p3', 'p4', 'p5'].every((id) => ch.get(id) === 'push')).toBe(true);
    expect(ch.get('p6')).toBe('today');
  });
  it('pushedToday 已超额度时，普通高分不再走 push，改走 today', () => {
    const ch = assignChannels([item('a', 0.9)], DEFAULT_BUDGET, 5);
    expect(ch.get('a')).toBe('today');
  });
  it('today 只取前 3 条，其余进 brief', () => {
    const ranked = ['a', 'b', 'c', 'd', 'e'].map((id) => item(id, 0.3));
    const ch = assignChannels(ranked, DEFAULT_BUDGET, 0);
    expect(['a', 'b', 'c'].map((id) => ch.get(id))).toEqual(['today', 'today', 'today']);
    expect(['d', 'e'].map((id) => ch.get(id))).toEqual(['brief', 'brief']);
  });
  it('反例：低于 briefThreshold 的进 hold，不会挤进 today', () => {
    const ch = assignChannels([item('loud', 0.9), item('soft', 0.05)], DEFAULT_BUDGET, 0);
    expect(ch.get('loud')).toBe('push');
    expect(ch.get('soft')).toBe('hold');
  });
  it('输入乱序也按分数从高到低分配（推送额度用尽时 today 给分最高的三条）', () => {
    const ranked = [item('c', 0.2), item('a', 0.9), item('b', 0.4), item('d', 0.05)];
    const ch = assignChannels(ranked, DEFAULT_BUDGET, 6);
    expect(ch.get('a')).toBe('today');
    expect(ch.get('b')).toBe('today');
    expect(ch.get('c')).toBe('today');
    expect(ch.get('d')).toBe('hold');
  });
  it('空池给空表，不抛', () => expect(assignChannels([], DEFAULT_BUDGET, 0).size).toBe(0));
});

describe('nextWeight', () => {
  it('useful ×1.1，封顶 2.0', () => {
    expect(nextWeight(1, 'useful')).toBe(1.1);
    expect(nextWeight(1.9, 'useful')).toBe(2);
  });
  it('useless ×0.8，封底 0.2', () => {
    expect(nextWeight(1, 'useless')).toBe(0.8);
    expect(nextWeight(0.21, 'useless')).toBe(0.2);
  });
  it('mute 直接把同类别压到 0.2，不再按倍率算', () => expect(nextWeight(2, 'mute')).toBe(0.2));
  it('反例：权重不会越界到 0.2–2.0 之外', () => {
    for (const v of [0, 0.1, 5, 99] as number[]) {
      const w = nextWeight(v, 'useful');
      expect(w).toBeGreaterThanOrEqual(0.2);
      expect(w).toBeLessThanOrEqual(2);
    }
  });
});

describe('lossForDeadline', () => {
  it('证件类固定 4', () => {
    expect(lossForDeadline('asset_doc')).toBe(4);
    expect(lossForDeadline('doc', 500)).toBe(4);
  });
  it('钱 ≥ 1000 元为 4，否则 3', () => {
    expect(lossForDeadline('money', 1000)).toBe(4);
    expect(lossForDeadline('money', 999)).toBe(3);
  });
  it('反例：金额缺失或 null 不给满分，按 3', () => {
    expect(lossForDeadline('money')).toBe(3);
    expect(lossForDeadline('money', null)).toBe(3);
  });
});
