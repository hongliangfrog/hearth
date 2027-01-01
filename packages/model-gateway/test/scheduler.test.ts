import { describe, expect, it } from 'vitest';
import { ProviderQueue } from '../src/scheduler.js';

describe('ProviderQueue', () => {
  it('并发上限内立即获得', async () => {
    const q = new ProviderQueue(2);
    const a = await q.acquire('batch');
    const b = await q.acquire('batch');
    expect(q.stats.running).toBe(2);
    a.release();
    b.release();
    expect(q.stats.running).toBe(0);
  });

  it('按优先级出队：interactive > deadline > batch', async () => {
    const q = new ProviderQueue(1);
    const first = await q.acquire('deadline');
    const order: string[] = [];
    const pBatch = q.acquire('batch').then((s) => (order.push('batch'), s));
    const pDeadline = q.acquire('deadline').then((s) => (order.push('deadline'), s));
    const pInteractive = q.acquire('interactive').then((s) => (order.push('interactive'), s));

    first.release();
    (await pInteractive).release();
    (await pDeadline).release();
    (await pBatch).release();
    expect(order).toEqual(['interactive', 'deadline', 'batch']);
  });

  it('交互请求抢占正在运行的 batch 请求', async () => {
    const q = new ProviderQueue(1);
    const batch = await q.acquire('batch');
    expect(batch.preempted.aborted).toBe(false);
    const pInteractive = q.acquire('interactive');
    expect(batch.preempted.aborted).toBe(true);
    batch.release();
    const interactive = await pInteractive;
    expect(interactive.preempted.aborted).toBe(false);
    interactive.release();
  });

  it('不抢占 deadline 请求', async () => {
    const q = new ProviderQueue(1);
    const deadline = await q.acquire('deadline');
    const p = q.acquire('interactive');
    expect(deadline.preempted.aborted).toBe(false);
    deadline.release();
    (await p).release();
  });

  it('排队中取消会移出队列', async () => {
    const q = new ProviderQueue(1);
    const held = await q.acquire('interactive');
    const ac = new AbortController();
    const p = q.acquire('batch', ac.signal);
    expect(q.stats.waiting).toBe(1);
    ac.abort();
    await expect(p).rejects.toThrow(/取消/);
    expect(q.stats.waiting).toBe(0);
    held.release();
  });

  it('release 重复调用只释放一次', async () => {
    const q = new ProviderQueue(1);
    const a = await q.acquire('batch');
    const pB = q.acquire('batch');
    a.release();
    a.release();
    const b = await pB;
    expect(q.stats.running).toBe(1);
    b.release();
  });
});
