import type { Logger } from '@hearth/core';
import { errorMessage } from '@hearth/core';
import type { Notifier } from '@hearth/notify';
import type { ButlerTask, Store } from '@hearth/store';
import type { ConversationService } from './conversation.js';

/*
 * 管家任务执行器（docs/GAP_ANALYSIS.md 3.1）：
 * 主人交代一件事（例如“帮我查一下今年个税专项附加扣除有哪些变化，对我们家有什么影响”），
 * 任务进入队列，由智能体（默认 DeepSeek Harness）在后台处理；完成后推送结果、写入管家日志。
 *
 * - 并发上限：同时只跑 maxConcurrent 个任务（家里的推理资源有限）；
 * - 每个任务在自己的会话里执行：过程和结果都能在对话页看到，也可以接着追问；
 * - 超时由引擎适配器负责（dsh 的 timeoutMs），这里再加一个总上限兜底；
 * - Hearth 重启时，运行中的任务先自动重排一次（引擎子进程不在了，但主人交代的事不能丢）；
 *   重排过一次还不行才标为失败。
 */

export interface TaskRunnerOptions {
  store: Store;
  conversations: ConversationService;
  notifier: Notifier;
  logger: Logger;
  maxConcurrent?: number;
  /** 单个任务的总时长上限 */
  timeoutMs?: number;
  now?: () => Date;
  /**
   * 任务结束钩子（R06 M7，SPEC §13.6 步骤 5）：done/failed/cancelled 都回调一次，ok 表示是否成功。
   * bootstrap 注入：专家建议据此把会话移出 generatingConversations。出错只记日志，不影响任务收尾。
   * （偏离 SPEC：额外带 scope，因为 byConversation/setStatus 需按主人隔离，而库面无跨主人的会话查询。）
   */
  onFinished?: (
    task: { id: string; conversationId: string; scope: { householdId: string; memberId: string } },
    ok: boolean,
  ) => void;
}

/** 后台任务的提示：说明这是异步交代的事，要求给出可以直接用的结果。 */
export function taskPrompt(prompt: string): string {
  return [
    '（这是主人交代给管家在后台处理的一件事，主人现在不在对话中。）',
    '请独立完成：需要家里的数据时用 Hearth 工具查，需要外部信息时查资料；',
    '最后给出一份可以直接用的结果：先用一两句话说结论，再分点列出依据和建议的下一步。',
    '需要主人确认的操作不要自己执行，写在结果里请主人决定。',
    '',
    `交代的事：${prompt}`,
  ].join('\n');
}

export class TaskRunner {
  private readonly running = new Map<string, AbortController>();
  private readonly max: number;
  private readonly timeoutMs: number;

  constructor(private readonly options: TaskRunnerOptions) {
    this.max = options.maxConcurrent ?? 1;
    this.timeoutMs = options.timeoutMs ?? 20 * 60_000;
  }

  private now(): Date {
    return (this.options.now ?? (() => new Date()))();
  }

  /** 安全触发任务结束钩子：钩子自身出错只记日志，绝不影响任务收尾与通知。 */
  private fireFinished(
    task: { id: string; conversationId: string; scope: { householdId: string; memberId: string } },
    ok: boolean,
  ): void {
    if (!this.options.onFinished) return;
    try {
      this.options.onFinished(task, ok);
    } catch (err) {
      this.options.logger.warn({ task: task.id, err: errorMessage(err) }, '任务结束钩子出错');
    }
  }

  /** 启动时调用：上次中断的任务先自动重排一次，重排过的才标失败。 */
  recover(): { requeued: number; failed: number } {
    const requeued = this.options.store.tasks.requeueInterrupted();
    const failed = this.options.store.tasks.failInterrupted(this.now());
    return { requeued, failed };
  }

  /** 调度器每轮调用：领取排队中的任务并在后台执行（不等待完成）。返回本轮启动的任务数。 */
  pump(): number {
    let started = 0;
    const free = this.max - this.running.size;
    if (free <= 0) return 0;
    for (const t of this.options.store.tasks.queued(free, this.now())) {
      if (!this.options.store.tasks.claim(t.id, this.now())) continue;
      started++;
      void this.run(t);
    }
    return started;
  }

  /** 取消：排队中的直接取消，运行中的中止引擎。 */
  cancel(scope: { householdId: string; memberId: string }, id: string): boolean {
    const t = this.options.store.tasks.get(scope, id);
    if (!t || (t.status !== 'queued' && t.status !== 'running')) return false;
    const ac = this.running.get(id);
    if (ac) ac.abort();
    this.options.store.tasks.finish(id, { status: 'cancelled', toolCalls: 0 }, this.now());
    this.fireFinished({ id, conversationId: t.conversationId, scope }, false);
    return true;
  }

  /** 等待所有运行中的任务结束（测试与优雅退出用）。 */
  async drain(): Promise<void> {
    while (this.running.size > 0) await new Promise((r) => setTimeout(r, 20));
  }

  stopAll(): void {
    for (const ac of this.running.values()) ac.abort();
  }

  private async run(t: ButlerTask & { householdId: string }): Promise<void> {
    const { store, conversations, notifier, logger } = this.options;
    const scope = { householdId: t.householdId, memberId: t.ownerMemberId };
    const ac = new AbortController();
    this.running.set(t.id, ac);
    const timer = setTimeout(() => ac.abort(), this.timeoutMs);
    let text = '';
    let toolCalls = 0;
    let error: string | undefined;
    try {
      for await (const e of conversations.send(
        scope,
        t.conversationId,
        taskPrompt(t.prompt),
        ac.signal,
      )) {
        if (e.type === 'text') text += e.delta;
        else if (e.type === 'tool_call') toolCalls++;
        else if (e.type === 'error') error = e.message;
      }
    } catch (err) {
      error = errorMessage(err);
    } finally {
      clearTimeout(timer);
      this.running.delete(t.id);
    }

    // 已被取消：cancel() 已写入状态
    if (store.tasks.get(scope, t.id)?.status === 'cancelled') return;
    const aborted = ac.signal.aborted;
    const ok = !error && !aborted && text.trim() !== '';
    const now = this.now();
    // 模型暂时不可用导致的失败：10 分钟后自动重试一次（docs/ENTERPRISE_ROUNDS.md R3.4），不打扰主人
    if (!ok && !aborted && isTransient(error) && store.tasks.retryLater(t.id, 10 * 60_000, now)) {
      logger.warn({ task: t.id, error }, '管家任务暂时失败，10 分钟后重试');
      return;
    }
    store.tasks.finish(
      t.id,
      ok
        ? { status: 'done', result: text.trim(), toolCalls }
        : {
            status: 'failed',
            error: aborted ? '处理超时' : (error ?? '没有得到结果'),
            toolCalls,
            result: text.trim() || undefined,
          },
      now,
    );
    this.fireFinished({ id: t.id, conversationId: t.conversationId, scope }, ok);
    if (ok) {
      store.journal.add(scope, {
        kind: 'task.done',
        actor: `engine:${t.engineId}`,
        summary: `办完：${t.title}`,
        at: now,
      });
    }
    // 结果推送：第一段作为摘要（完整结果在 App 里看）。复盘失败不打扰主人
    if (t.kind === 'review' && !ok) return;
    // 专家建议由 AdviceService.publish 自己发通知，这里不再推通用的“办完：…”
    if (t.kind === 'advice') return;
    const summary = ok
      ? firstParagraph(text)
      : `没办成：${aborted ? '处理超时' : (error ?? '没有得到结果')}`;
    const sent = await notifier
      .send(t.ownerMemberId, {
        title:
          t.kind === 'review' ? '今天的复盘' : ok ? `办好了：${t.title}` : `没办成：${t.title}`,
        body: summary,
        priority: 3,
        tags: [ok ? 'white_check_mark' : 'warning'],
        ref: { taskId: t.id },
      })
      .catch(() => false);
    logger.info(
      { task: t.id, status: ok ? 'done' : 'failed', toolCalls, notified: sent },
      '管家任务结束',
    );
  }
}

/** 值得重试的失败：模型忙、网络、超时、服务端错误。导出供测试。 */
export function isTransient(error: string | undefined): boolean {
  if (!error) return false;
  return /太忙|稍后再试|连不上|网络|超时|中断|暂时|没有可用的模型|HTTP 5\d\d|429|ECONN|fetch failed/i.test(
    error,
  );
}

function firstParagraph(text: string): string {
  const p = text.trim().split(/\n\s*\n/)[0] ?? '';
  return p.length > 160 ? `${p.slice(0, 157)}…` : p;
}
