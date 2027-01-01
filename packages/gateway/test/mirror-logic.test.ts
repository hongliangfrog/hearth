/**
 * 提醒双保险的纯逻辑（需求 15.1、15.3、15.5）：去重键、截止节点、镜像合并、漏发检测。
 *
 * 下面「固定样例」那一组的输入输出必须与 Android 的 AlarmKeysTest 完全一致
 * （docs/R05_PLAN.md W2：这组样例原样抄进 Kotlin 的 AlarmKeysTest）。
 */
import { describe, expect, it } from 'vitest';
import {
  MISS_GRACE_MS,
  buildMirror,
  deadlineItems,
  deadlineKey,
  detectMisses,
  reminderItem,
  reminderKey,
} from '../src/mirror-logic.js';

const MIN = 60_000;
const HOUR = 3_600_000;
const DAY = 86_400_000;

const iso = (ms: number) => new Date(ms).toISOString();

describe('固定样例：两端必须算出同一个键（需求 15.3）', () => {
  const golden: Array<[string, string, string]> = [
    // [提醒 ID, dueAt（UTC ISO）, 期望的键]
    ['rem_1', '1970-01-01T00:00:00.000Z', 'rem:rem_1:0'],
    ['rem_2', '2000-01-01T00:00:00.000Z', 'rem:rem_2:946684800000'],
    ['rem_3', '2026-01-01T00:00:00.000Z', 'rem:rem_3:1767225600000'],
  ];
  for (const [id, dueAt, want] of golden) {
    it(`reminderKey(${id}, ${dueAt}) = ${want}`, () => {
      expect(reminderKey(id, dueAt)).toBe(want);
    });
  }

  // 截止节点：mat:<matterId>:<stage>，stage ∈ 7d / 3d / 1d / due
  it('deadlineKey 的三个固定样例', () => {
    expect(deadlineKey('mat_9', '7d')).toBe('mat:mat_9:7d');
    expect(deadlineKey('mat_9', '1d')).toBe('mat:mat_9:1d');
    expect(deadlineKey('mat_9', 'due')).toBe('mat:mat_9:due');
  });

  it('认不出的时间原样带进键里，不会变成 NaN', () => {
    expect(reminderKey('rem_1', '后天王上午')).toBe('rem:rem_1:后天王上午');
  });

  it('重复提醒的每一次到点都是新的键', () => {
    const a = reminderKey('rem_1', iso(1_700_000_000_000));
    const b = reminderKey('rem_1', iso(1_700_000_000_000 + DAY));
    expect(a).not.toBe(b);
  });
});

describe('reminderItem：镜像条目与触发记录共用同一个键', () => {
  it('键、时刻、重复规则都带上；没有备注就不多出空字段', () => {
    const due = 1_767_225_600_000;
    const item = reminderItem({ id: 'rem_1', title: '交物业费', dueAt: iso(due), repeat: 'weekly', note: null });
    expect(item).toEqual({
      key: `rem:rem_1:${due}`,
      kind: 'reminder',
      id: 'rem_1',
      title: '交物业费',
      at: iso(due),
      repeat: 'weekly',
    });
    expect(reminderItem({ id: 'rem_1', title: 't', dueAt: iso(due), repeat: 'none', note: '备注' }).body).toBe('备注');
  });
});

describe('deadlineItems：只排未来的截止节点（需求 15.1）', () => {
  const deadline = '2026-10-08T00:00:00.000Z';

  it('提前 2 天看：只剩 1 天和到点两个节点', () => {
    const items = deadlineItems({ id: 'mat_1', title: '续保', deadlineAt: deadline }, new Date('2026-10-06T00:00:00.000Z'));
    expect(items.map((i) => i.stage)).toEqual(['1d', 'due']);
    expect(items.map((i) => i.key)).toEqual(['mat:mat_1:1d', 'mat:mat_1:due']);
    expect(items.map((i) => i.title)).toEqual(['还剩 1 天：续保', '已到截止：续保']);
    expect(items.map((i) => i.at)).toEqual(['2026-10-07T00:00:00.000Z', deadline]);
  });

  it('提前 20 天看：四个节点全排', () => {
    const items = deadlineItems({ id: 'mat_1', title: '续保', deadlineAt: deadline }, new Date('2026-09-18T00:00:00.000Z'));
    expect(items.map((i) => i.stage)).toEqual(['7d', '3d', '1d', 'due']);
  });

  it('刚好落在"现在"的节点不再排（不会立刻响一次）', () => {
    const items = deadlineItems({ id: 'mat_1', title: 'x', deadlineAt: deadline }, new Date('2026-10-07T00:00:00.000Z'));
    expect(items.map((i) => i.stage)).toEqual(['due']);
  });

  it('没有截止时间、时间格式不对 → 空；kind 恒为 deadline', () => {
    expect(deadlineItems({ id: 'm', title: 'x', deadlineAt: null }, new Date())).toEqual([]);
    expect(deadlineItems({ id: 'm', title: 'x', deadlineAt: '明天' }, new Date())).toEqual([]);
    const items = deadlineItems({ id: 'm', title: 'x', deadlineAt: deadline }, new Date('2026-01-01T00:00:00.000Z'));
    expect(items.every((i) => i.kind === 'deadline')).toBe(true);
  });
});

describe('buildMirror：合并、去重、排序、限量（需求 15.3）', () => {
  const now = new Date('2026-10-06T00:00:00.000Z');
  const rem = (id: string, dueMs: number, title = '提醒') => ({
    id,
    title,
    dueAt: iso(dueMs),
    repeat: 'none',
    note: null,
  });

  it('同一提醒重复出现只留一条（键相同）', () => {
    const due = now.getTime() + HOUR;
    const items = buildMirror([rem('rem_1', due), rem('rem_1', due)], [], now);
    expect(items).toHaveLength(1);
  });

  it('提醒与截止节点合起来按触发时刻从早到晚', () => {
    const late = now.getTime() + 40 * HOUR;
    const items = buildMirror(
      [rem('rem_1', late)],
      [{ id: 'mat_1', title: '续保', deadlineAt: '2026-10-07T00:00:00.000Z' }],
      now,
    );
    expect(items.map((i) => i.kind)).toEqual(['deadline', 'reminder']);
    expect(items.map((i) => i.at)).toEqual(['2026-10-07T00:00:00.000Z', iso(late)]);
  });

  it('超过宽限已过去的提醒不再排；宽限内的还排（避免刚响过的又被注册一次）', () => {
    expect(buildMirror([rem('rem_old', now.getTime() - MISS_GRACE_MS - MIN)], [], now)).toEqual([]);
    expect(buildMirror([rem('rem_recent', now.getTime() - MISS_GRACE_MS + MIN)], [], now)).toHaveLength(1);
  });

  it('默认最多 60 条，且留下的是最近的', () => {
    const many = Array.from({ length: 100 }, (_, i) => rem(`rem_${i}`, now.getTime() + (i + 1) * HOUR));
    const items = buildMirror(many, [], now);
    expect(items).toHaveLength(60);
    expect(items[0]!.id).toBe('rem_0');
    expect(items[59]!.id).toBe('rem_59');
    expect(buildMirror(many, [], now, 5)).toHaveLength(5);
  });

  it('截止节点没有家庭权限之外的内容：matterId 就是 id 字段', () => {
    const items = buildMirror([], [{ id: 'mat_7', title: 'x', deadlineAt: '2026-12-01T00:00:00.000Z' }], now);
    for (const i of items) expect(i.id).toBe('mat_7');
  });
});

describe('detectMisses：到期 5 分钟后才算漏发（需求 15.5）', () => {
  const now = new Date('2026-10-06T00:00:00.000Z');
  const due = (offsetMs: number) => ({ key: 'k', at: iso(now.getTime() + offsetMs) });
  const none = new Set<string>();

  it('宽限期正好 5 分钟', () => {
    expect(MISS_GRACE_MS).toBe(5 * MIN);
    expect(detectMisses([due(-4 * MIN)], none, now)).toEqual([]);
    expect(detectMisses([due(-6 * MIN)], none, now)).toHaveLength(1);
  });

  it('镜像或服务端任一侧记过触发就不算漏发', () => {
    const fired = new Set(['rem:rem_1:1767225600000']);
    expect(detectMisses([{ key: 'rem:rem_1:1767225600000', at: iso(now.getTime() - DAY) }], fired, now)).toEqual([]);
    expect(detectMisses([{ key: 'rem:rem_2:1767225600000', at: iso(now.getTime() - DAY) }], fired, now)).toHaveLength(1);
  });

  it('还没到期的、时间格式不对的都不算漏发', () => {
    expect(detectMisses([due(HOUR)], none, now)).toEqual([]);
    expect(detectMisses([{ key: 'k', at: '明天' }], none, now)).toEqual([]);
  });

  it('宽限可以按调用方给的口径放宽（补发扫描用更长窗口）', () => {
    expect(detectMisses([due(-6 * MIN)], none, now, 10 * MIN)).toEqual([]);
  });

  it('漏发条目原样返回（键 + 应触发时刻），供补发和诊断页使用', () => {
    const misses = detectMisses([{ key: 'mat:mat_1:due', at: iso(now.getTime() - DAY) }], none, now);
    expect(misses).toEqual([{ key: 'mat:mat_1:due', at: iso(now.getTime() - DAY) }]);
  });
});
