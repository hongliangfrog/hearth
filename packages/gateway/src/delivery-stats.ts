/*
 * 通知送达时延统计（E1-09）：进程内环形缓冲，不加表。
 * 手机拉取收件箱时记录“写入 → 被拉走”的最大时延；诊断页读 p50 / p95。
 */
interface Sample {
  at: number;
  lagMs: number;
}

const WINDOW_MS = 7 * 86_400_000;
const MAX_SAMPLES = 2000;

export class DeliveryStats {
  private samples: Sample[] = [];

  record(lagMs: number, at = Date.now()): void {
    if (!Number.isFinite(lagMs) || lagMs < 0) return;
    this.samples.push({ at, lagMs });
    if (this.samples.length > MAX_SAMPLES) this.samples.splice(0, this.samples.length - MAX_SAMPLES);
  }

  /** 最近 7 天的分位数；没有样本时返回 null。 */
  summary(now = Date.now()): { p50Ms: number; p95Ms: number; samples: number } | null {
    const live = this.samples.filter((s) => now - s.at <= WINDOW_MS).map((s) => s.lagMs);
    if (live.length === 0) return null;
    live.sort((a, b) => a - b);
    return { p50Ms: percentile(live, 0.5), p95Ms: percentile(live, 0.95), samples: live.length };
  }
}

/** 最近邻分位数（升序数组）。 */
export function percentile(sorted: number[], p: number): number {
  if (sorted.length === 0) return 0;
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1));
  return sorted[idx] ?? 0;
}

export const deliveryStats = new DeliveryStats();
