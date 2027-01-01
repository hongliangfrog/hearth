/*
 * 诊断聚合（需求 20.2、20.3）：App 诊断页一次拿到所有需要的信息。
 * 纯函数部分：性能目标判定、费用汇总文案；I/O 由路由收集后传入。
 */

export const PERF_TARGETS = {
  /** fast 档首字 < 2 秒 */
  firstTokenMs: 2000,
  /** 简单指令（一句话办完）总耗时 < 5 秒 */
  simpleTotalMs: 5000,
  /** Phone_Core 冷启动 < 10 秒 */
  coldStartMs: 10_000,
} as const;

export interface PerfVerdict {
  metric: 'first_token' | 'simple_total' | 'cold_start';
  label: string;
  target: number;
  actual: number | null;
  /** null 表示还没有足够样本 */
  ok: boolean | null;
}

/** 性能目标验证（需求 20.3）。样本少于 5 条时不下结论。 */
export function judgePerformance(input: {
  n: number;
  firstTokenP50: number | null;
  totalP50: number | null;
  coldStartMs: number | null;
}): PerfVerdict[] {
  const enough = input.n >= 5;
  const v = (metric: PerfVerdict['metric'], label: string, target: number, actual: number | null, needSamples: boolean): PerfVerdict => ({
    metric,
    label,
    target,
    actual,
    ok: actual === null || (needSamples && !enough) ? null : actual <= target,
  });
  return [
    v('first_token', '首字出现（中位数）', PERF_TARGETS.firstTokenMs, input.firstTokenP50, true),
    v('simple_total', '简单指令完成（中位数）', PERF_TARGETS.simpleTotalMs, input.totalP50, true),
    v('cold_start', '冷启动', PERF_TARGETS.coldStartMs, input.coldStartMs, false),
  ];
}

export interface TraceLine {
  id: string;
  at: string;
  engine: string;
  model: string;
  status: string;
  totalMs: number | null;
  firstTokenMs: number | null;
  costCny: number;
  calls: number;
  failedCalls: number;
  issues: string[];
  doneCount: number;
  decideCount: number;
}

/** 把一条 turn_trace 压成诊断页的一行。 */
export function toTraceLine(t: {
  id: string;
  createdAt: string;
  engine?: string | null;
  model?: string | null;
  status: string;
  totalMs?: number | null;
  firstTokenMs?: number | null;
  costCny?: number;
  calls?: unknown[];
  issues?: Array<{ code: string; detail?: string }>;
  resultCard?: unknown;
}): TraceLine {
  const calls = (t.calls ?? []) as Array<{ ok?: boolean }>;
  const card = (t.resultCard ?? {}) as { done?: unknown[]; decide?: unknown[] };
  return {
    id: t.id,
    at: t.createdAt,
    engine: t.engine ?? '',
    model: t.model ?? '',
    status: t.status,
    totalMs: t.totalMs ?? null,
    firstTokenMs: t.firstTokenMs ?? null,
    costCny: t.costCny ?? 0,
    calls: calls.length,
    failedCalls: calls.filter((c) => c.ok === false).length,
    issues: (t.issues ?? []).map((i) => (i.detail ? `${i.code}:${i.detail}` : i.code)),
    doneCount: card.done?.length ?? 0,
    decideCount: card.decide?.length ?? 0,
  };
}
