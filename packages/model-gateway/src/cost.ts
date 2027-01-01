/*
 * 费用估算（需求 18.3、18.4）：按模型单价（元 / 百万 token）× 用量，写入 model_usage 与 turn_trace。
 * 纯函数；单价在 hearth.yaml 的 cost.prices 里配置，没配的模型按 0 计（不会乱猜）。
 */

export interface PriceTable {
  [modelId: string]: { inputPerM: number; outputPerM: number };
}

export interface Usage {
  promptTokens: number;
  outputTokens: number;
}

/** 估算一次调用的费用（元），保留 6 位小数。 */
export function estimateCostCny(prices: PriceTable, modelId: string, usage: Usage): number {
  const p = prices[modelId];
  if (!p) return 0;
  const v = (usage.promptTokens * p.inputPerM + usage.outputTokens * p.outputPerM) / 1_000_000;
  return Math.round(v * 1e6) / 1e6;
}

/** 多次调用合计（用于 turn_trace 的 cost 字段）。 */
export function sumCost(calls: Array<{ costCny: number }>): number {
  return Math.round(calls.reduce((s, c) => s + c.costCny, 0) * 1e6) / 1e6;
}

/** 当前 UTC 月份 YYYY-MM。 */
export function monthOf(d: Date): string {
  return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}`;
}

/** 给主人看的费用文案。 */
export function formatCny(v: number): string {
  if (v >= 100) return `¥${v.toFixed(0)}`;
  if (v >= 1) return `¥${v.toFixed(2)}`;
  if (v === 0) return '¥0';
  return `¥${v.toFixed(3)}`;
}

/** 预算提示文案；ok 时返回 undefined。 */
export function budgetMessage(spent: number, budget: number): string | undefined {
  if (!(budget > 0)) return undefined;
  const pct = Math.round((spent / budget) * 100);
  if (spent >= budget) return `本月模型费用已达预算（${formatCny(spent)} / ${formatCny(budget)}），现在只用快速档，想继续用深度思考请在设置里调高预算。`;
  if (pct >= 80) return `本月模型费用已用 ${pct}%（${formatCny(spent)} / ${formatCny(budget)}）。`;
  return undefined;
}
