/**
 * 诊断页的两个纯函数（需求 20.2、20.3）：性能目标判定、一条 turn_trace 压成一行。
 */
import { describe, expect, it } from 'vitest';
import { PERF_TARGETS, judgePerformance, toTraceLine } from '../src/diagnostics.js';
import type { PerfVerdict } from '../src/diagnostics.js';

function perf(input: {
  n?: number;
  firstTokenP50?: number | null;
  totalP50?: number | null;
  coldStartMs?: number | null;
}): PerfVerdict[] {
  // 显式传 null 是“这项没有数据”，不能被 ?? 当成没传而填上默认值，
  // 所以这里区分“键在不在”，而不是“值是不是 null”。
  const pick = <K extends keyof typeof input>(key: K, fallback: number): number | null =>
    key in input ? (input[key] as number | null) : fallback;
  return judgePerformance({
    n: input.n ?? 10,
    firstTokenP50: pick('firstTokenP50', 1200),
    totalP50: pick('totalP50', 3000),
    coldStartMs: pick('coldStartMs', 4200),
  });
}

describe('judgePerformance：三个性能目标（需求 20.3）', () => {
  it('目标固定：首字 2 秒、简单指令 5 秒、冷启动 10 秒', () => {
    expect(PERF_TARGETS).toEqual({ firstTokenMs: 2000, simpleTotalMs: 5000, coldStartMs: 10_000 });
  });

  it('样本够、都在目标内 → 三项全达标', () => {
    const rows = perf({});
    expect(rows.map((v) => v.metric)).toEqual(['first_token', 'simple_total', 'cold_start']);
    expect(rows.map((v) => v.ok)).toEqual([true, true, true]);
    expect(rows.map((v) => v.target)).toEqual([2000, 5000, 10_000]);
  });

  it('标签是给诊断页看的中文', () => {
    expect(perf({}).map((v) => v.label)).toEqual([
      '首字出现（中位数）',
      '简单指令完成（中位数）',
      '冷启动',
    ]);
  });

  it('刚好等于目标算达标，超出 1 毫秒不达标', () => {
    expect(perf({ firstTokenP50: PERF_TARGETS.firstTokenMs })[0]!.ok).toBe(true);
    expect(perf({ firstTokenP50: PERF_TARGETS.firstTokenMs + 1 })[0]!.ok).toBe(false);
    expect(perf({ coldStartMs: PERF_TARGETS.coldStartMs + 1 })[2]!.ok).toBe(false);
  });

  it('样本少于 5 条不下结论（ok 为 null，数值照实返回）', () => {
    const rows = perf({ n: 4 });
    expect(rows.map((v) => v.ok)).toEqual([null, null, true]);
    expect(rows[0]!.actual).toBe(1200);
    // 5 条是判定门槛
    expect(perf({ n: 5 })[0]!.ok).toBe(true);
  });

  it('一项不达标不影响另一项的结论', () => {
    const rows = perf({ firstTokenP50: 3000, totalP50: 1000 });
    expect(rows.map((v) => v.ok)).toEqual([false, true, true]);
  });

  it('没有数据 → ok 为 null，而不是"不达标"', () => {
    const rows = perf({ n: 0, firstTokenP50: null, totalP50: null, coldStartMs: null });
    expect(rows.map((v) => v.ok)).toEqual([null, null, null]);
    expect(rows.map((v) => v.actual)).toEqual([null, null, null]);
  });
});

describe('toTraceLine：一条 turn_trace 压成诊断页一行（需求 20.2）', () => {
  const base = { id: 'turn_1', createdAt: '2026-10-06T00:00:00.000Z', status: 'done' };

  it('缺字段给空串 / 0 / null，不留 undefined（App 侧不用逐字段判空）', () => {
    expect(toTraceLine(base)).toEqual({
      id: 'turn_1',
      at: '2026-10-06T00:00:00.000Z',
      engine: '',
      model: '',
      status: 'done',
      totalMs: null,
      firstTokenMs: null,
      costCny: 0,
      calls: 0,
      failedCalls: 0,
      issues: [],
      doneCount: 0,
      decideCount: 0,
    });
  });

  it('engine / model 是 null 也压成空串', () => {
    const line = toTraceLine({ ...base, engine: null, model: null });
    expect([line.engine, line.model]).toEqual(['', '']);
  });

  it('调用次数看数组长度，失败只认 ok === false', () => {
    const line = toTraceLine({
      ...base,
      calls: [{ ok: true }, { ok: false }, { ok: false, err: 'x' }, {}],
    });
    expect(line.calls).toBe(4);
    expect(line.failedCalls).toBe(2);
  });

  it('问题条目：有 detail 拼成 code:detail，没有就只留 code', () => {
    const line = toTraceLine({
      ...base,
      issues: [{ code: 'tool_failed', detail: 'remind.create' }, { code: 'no_result_card' }],
    });
    expect(line.issues).toEqual(['tool_failed:remind.create', 'no_result_card']);
  });

  it('结果卡里的 done / decide 计数，缺字段算 0', () => {
    expect(toTraceLine({ ...base, resultCard: { done: [1, 2], decide: [3] } })).toMatchObject({
      doneCount: 2,
      decideCount: 1,
    });
    expect(toTraceLine({ ...base, resultCard: {} }).doneCount).toBe(0);
  });

  it('状态与耗时原样带出（failed 也是同样的一行）', () => {
    const line = toTraceLine({
      ...base,
      status: 'failed',
      totalMs: 8000,
      firstTokenMs: 500,
      costCny: 0.12,
    });
    expect([line.status, line.totalMs, line.firstTokenMs, line.costCny]).toEqual([
      'failed',
      8000,
      500,
      0.12,
    ]);
  });
});
