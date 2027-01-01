/*
 * 模型调用的重试策略（需求 11.5）：
 *   瞬时错误（限流、超时、5xx、网络中断）→ 同一提供方重试 1 次 → 再切换备用提供方。
 *   来源级问题（401 / 402 / 403：Key 失效、欠费、无权限）→ 重试没有意义，直接切换。
 *   请求本身的问题（400 / 404 / 413 / 422）→ 不重试也不切换。
 *
 * 只重试"模型请求"，不涉及工具执行：工具由引擎在拿到模型回复之后才调用，
 * 已执行的工具带幂等键（需求 11.2），所以重新生成回复不会让工具重复执行。
 * 纯函数 + 极小的异步封装，便于测试。
 */

export type FailureClass = 'transient' | 'provider' | 'request';

export function classifyFailure(status: number | undefined): FailureClass {
  if (status === undefined) return 'transient';
  if (status === 401 || status === 402 || status === 403) return 'provider';
  if (status === 429 || status >= 500) return 'transient';
  return 'request';
}

/** 同一提供方上，第 attempt 次失败（从 0 起）之后是否应该再试一次。 */
export function shouldRetrySameProvider(cls: FailureClass, attempt: number, maxRetries = 1): boolean {
  return cls === 'transient' && attempt < maxRetries;
}

/** 下一步该做什么：同一提供方重试 / 换下一个候选 / 放弃。 */
export type NextStep = 'retry' | 'next_candidate' | 'give_up';

export function nextStep(status: number | undefined, attempt: number, maxRetries = 1): NextStep {
  const cls = classifyFailure(status);
  if (cls === 'request') return 'give_up';
  return shouldRetrySameProvider(cls, attempt, maxRetries) ? 'retry' : 'next_candidate';
}

/** 退避时间：800ms、1600ms……上限 3s，带一点抖动避免同时重试。 */
export function backoffMs(attempt: number, rand: () => number = Math.random): number {
  return Math.min(3000, 800 * 2 ** attempt) + Math.floor(rand() * 200);
}

/**
 * 对一个候选执行"尝试 → 瞬时错误重试一次"。返回成功结果，或抛出最后一次的错误（带 status）。
 * sleep 可注入，测试里不用真等。
 */
export async function withSameProviderRetry<T>(
  attempt: () => Promise<T>,
  opts: {
    isAborted: () => boolean;
    sleep?: (ms: number) => Promise<void>;
    maxRetries?: number;
    onRetry?: (info: { attempt: number; status: number | undefined }) => void;
  },
): Promise<T> {
  const sleep = opts.sleep ?? ((ms: number) => new Promise<void>((r) => setTimeout(r, ms)));
  let tries = 0;
  for (;;) {
    try {
      return await attempt();
    } catch (err) {
      const status = (err as { status?: number }).status;
      if (opts.isAborted()) throw err;
      if (nextStep(status, tries, opts.maxRetries ?? 1) !== 'retry') throw err;
      opts.onRetry?.({ attempt: tries, status });
      await sleep(backoffMs(tries));
      tries++;
    }
  }
}
