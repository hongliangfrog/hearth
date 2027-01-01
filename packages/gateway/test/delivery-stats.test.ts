/**
 * E1-09：送达时延统计（环形缓冲 + 分位数）。TODO 完成标准即这两块单测，全部带反例。
 */
import { describe, expect, it } from 'vitest';
import { DeliveryStats, percentile } from '../src/delivery-stats.js';

describe('percentile（最近邻，升序数组）', () => {
  it('空数组给 0，不抛', () => expect(percentile([], 0.5)).toBe(0));
  it('单点样本 p50/p95 都是它', () => {
    expect(percentile([100], 0.5)).toBe(100);
    expect(percentile([100], 0.95)).toBe(100);
  });
  it('20 个升序样本：p50=第10个，p95=第19个（向上取整口径）', () => {
    const s = Array.from({ length: 20 }, (_, i) => (i + 1) * 10);
    expect(percentile(s, 0.5)).toBe(100);
    expect(percentile(s, 0.95)).toBe(190);
  });
  it('p=1 取最大值，越界 p 钳进数组范围', () => {
    const s = [1, 2, 3];
    expect(percentile(s, 1)).toBe(3);
    expect(percentile(s, 0)).toBe(1);
    expect(percentile(s, 2)).toBe(3);
  });
});

describe('DeliveryStats 环形缓冲', () => {
  it('正常记录与汇总：p50/p95/样本数', () => {
    const d = new DeliveryStats();
    const t = 1_000_000;
    for (let i = 1; i <= 20; i++) d.record(i * 1000, t);
    const s = d.summary(t)!;
    expect(s.samples).toBe(20);
    expect(s.p50Ms).toBe(10_000);
    expect(s.p95Ms).toBe(19_000);
  });

  it('坏样本丢弃：负数、NaN、Infinity 不占位', () => {
    const d = new DeliveryStats();
    d.record(-1);
    d.record(Number.NaN);
    d.record(Number.POSITIVE_INFINITY);
    expect(d.summary()).toBeNull();
    d.record(50);
    expect(d.summary()!.samples).toBe(1);
  });

  it('超上限只留最近 2000 条（丢最旧）', () => {
    const d = new DeliveryStats();
    const t = 1_000_000;
    for (let i = 0; i < 2500; i++) d.record(10, t + i);
    const s = d.summary(t + 2500)!;
    expect(s.samples).toBe(2000);
  });

  it('7 天窗口：过期样本不进汇总；全过期给 null', () => {
    const d = new DeliveryStats();
    const now = 2_000_000_000_000;
    d.record(100, now - 8 * 86_400_000); // 8 天前
    expect(d.summary(now)).toBeNull();
    d.record(200, now - 6 * 86_400_000); // 6 天前，仍在窗口
    const s = d.summary(now)!;
    expect(s.samples).toBe(1);
    expect(s.p95Ms).toBe(200);
  });

  it('诊断口径样例：通知 ≤10 秒判定可直接由 p95 复现', () => {
    const d = new DeliveryStats();
    for (const lag of [800, 900, 9500, 12_000]) d.record(lag);
    const s = d.summary()!;
    expect(s.p95Ms).toBeGreaterThanOrEqual(9500);
  });
});
