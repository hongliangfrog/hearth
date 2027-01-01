import type { Priority } from '@hearth/core';
import { HearthError } from '@hearth/core';

const RANK: Record<Priority, number> = { interactive: 0, deadline: 1, batch: 2 };

interface Waiter {
  priority: Priority;
  seq: number;
  resolve: (slot: Slot) => void;
  reject: (err: unknown) => void;
  signal?: AbortSignal;
  onAbort?: () => void;
}

export interface Slot {
  /** 被更高优先级请求抢占时触发（只有 batch 请求会被抢占） */
  readonly preempted: AbortSignal;
  release(): void;
}

interface Running {
  priority: Priority;
  seq: number;
  controller: AbortController;
}

/**
 * 单个模型来源的推理调度：并发上限 + 优先级队列。
 * - 按 interactive > deadline > batch 的顺序出队，同级先到先得；
 * - 交互请求到来且没有空位时，抢占最早开始的 batch 请求（其调用方收到 preempted 信号，应当稍后重试）。
 */
export class ProviderQueue {
  private readonly waiting: Waiter[] = [];
  private readonly running = new Set<Running>();
  private seq = 0;

  constructor(private readonly concurrency: number) {}

  get stats(): { running: number; waiting: number; byPriority: Record<Priority, number> } {
    const byPriority: Record<Priority, number> = { interactive: 0, deadline: 0, batch: 0 };
    for (const w of this.waiting) byPriority[w.priority]++;
    return { running: this.running.size, waiting: this.waiting.length, byPriority };
  }

  acquire(priority: Priority, signal?: AbortSignal): Promise<Slot> {
    if (signal?.aborted) return Promise.reject(abortError());
    return new Promise<Slot>((resolve, reject) => {
      const waiter: Waiter = { priority, seq: this.seq++, resolve, reject, signal };
      if (signal) {
        waiter.onAbort = () => {
          const i = this.waiting.indexOf(waiter);
          if (i >= 0) this.waiting.splice(i, 1);
          reject(abortError());
        };
        signal.addEventListener('abort', waiter.onAbort, { once: true });
      }
      this.waiting.push(waiter);
      this.waiting.sort((a, b) => RANK[a.priority] - RANK[b.priority] || a.seq - b.seq);

      if (priority === 'interactive' && this.running.size >= this.concurrency) this.preemptBatch();
      this.pump();
    });
  }

  private preemptBatch(): void {
    let victim: Running | undefined;
    for (const r of this.running) {
      if (r.priority === 'batch' && (!victim || r.seq < victim.seq)) victim = r;
    }
    victim?.controller.abort(
      new HearthError('preempted', '推理资源被交互请求抢占，请稍后重试', 503),
    );
  }

  private pump(): void {
    while (this.running.size < this.concurrency && this.waiting.length > 0) {
      const waiter = this.waiting.shift();
      if (!waiter) break;
      if (waiter.onAbort) waiter.signal?.removeEventListener('abort', waiter.onAbort);

      const entry: Running = {
        priority: waiter.priority,
        seq: waiter.seq,
        controller: new AbortController(),
      };
      this.running.add(entry);
      let released = false;
      waiter.resolve({
        preempted: entry.controller.signal,
        release: () => {
          if (released) return;
          released = true;
          this.running.delete(entry);
          this.pump();
        },
      });
    }
  }
}

function abortError(): HearthError {
  return new HearthError('aborted', '请求已取消', 499);
}
