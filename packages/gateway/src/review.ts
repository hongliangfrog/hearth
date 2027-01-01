import { localDayRange, toLocalParts } from '@hearth/core';
import type { Scope, Store } from '@hearth/store';
import { describeCounts } from '@hearth/store';

/*
 * 管家每日复盘（docs/GAP_ANALYSIS.md 3.2）：从“会提醒”到“会思考”。
 *
 * 每天晚间（默认 21:30，在晚间汇报之后）为每位成员排一个 review 任务，交给智能体：
 * 读简报、管家日志、重点目标，给出不超过 5 条“明天可以做的事 / 需要注意的地方”。
 * 结果作为任务完成推送，并出现在“交代的事”里，主人可以接着追问或把建议变成事务。
 *
 * 默认关闭（小模型写不好复盘，还占用推理资源）：config/hearth.yaml 的 review.enabled 打开。
 */

export interface ReviewOptions {
  enabled: boolean;
  hour: number;
  minute: number;
  timezone: string;
  engineId: () => string;
}

/** 复盘任务的提示：只给结构和约束，数据让智能体自己用 Hearth 工具查。 */
export function reviewPrompt(summary: string | undefined): string {
  return [
    '请为这个家做今天的复盘。',
    '1. 先用 butler_briefing 看进行中的事和本周支出，用 goals_overview 看重点目标；',
    '2. 找出：快到期但还没处理的事、和重点目标相关的新情况、支出上值得注意的变化；',
    '3. 给出不超过 5 条明天可以做的事，每条一句话，说清楚为什么；',
    '4. 如果一切正常，就说“今天没有需要特别注意的事”，不要硬凑。',
    '不要执行任何修改操作，只提建议。',
    summary ? `（参考：今天管家${summary}）` : '',
  ]
    .filter(Boolean)
    .join('\n');
}

export class DailyReview {
  constructor(
    private readonly deps: { store: Store; now?: () => Date },
    private readonly opts: ReviewOptions,
  ) {}

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 调度器每轮调用。返回本轮排入的复盘任务数。 */
  tick(scopes: Scope[]): number {
    if (!this.opts.enabled) return 0;
    const now = this.now();
    const p = toLocalParts(now, this.opts.timezone);
    const minutes = p.hour * 60 + p.minute;
    const at = this.opts.hour * 60 + this.opts.minute;
    // 到点后 2 小时内有效（服务在那之后才启动就不补了）
    if (minutes < at || minutes >= at + 120) return 0;
    const today = localDayRange(now, this.opts.timezone);
    let n = 0;
    for (const scope of scopes) {
      if (this.deps.store.tasks.existsSince(scope, 'review', today.start)) continue;
      const summary = describeCounts(this.deps.store.journal.counts(scope, today.start, today.end));
      const engineId = this.opts.engineId();
      const conversation = this.deps.store.conversations.create(scope, engineId, '管家复盘');
      this.deps.store.tasks.create(scope, {
        engineId,
        conversationId: conversation.id,
        kind: 'review',
        title: '今天的复盘',
        prompt: reviewPrompt(summary),
        at: now,
      });
      n++;
    }
    return n;
  }
}
