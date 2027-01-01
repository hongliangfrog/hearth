import type { Logger } from '@hearth/core';
import { errorMessage, formatLocal, nextOccurrence } from '@hearth/core';
import type { Notifier } from '@hearth/notify';
import type { Store } from '@hearth/store';

export interface SchedulerOptions {
  store: Store;
  notifier: Notifier;
  logger: Logger;
  timezone: string;
  intervalMs: number;
  now?: () => Date;
  /** 每轮提醒之后执行的附加任务（主动引擎规划与投放、清理）。失败只记日志，不影响提醒 */
  extraTick?: () => Promise<void>;
}

/**
 * 确定性调度器：按固定间隔扫描到期提醒并推送，不依赖大模型。
 * 大模型或引擎不可用时，提醒照常发出。
 *
 * 可靠性约定：
 * - 推送成功才标记为已通知；失败下一轮重试；
 * - 重复提醒推送后推进到下一次（跳过已错过的周期，只补发一次）。
 */
export class ReminderScheduler {
  private timer: NodeJS.Timeout | undefined;
  private running = false;

  constructor(private readonly options: SchedulerOptions) {}

  start(): void {
    void this.tick();
    this.timer = setInterval(() => void this.tick(), this.options.intervalMs);
    this.timer.unref();
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
  }

  async tick(): Promise<number> {
    if (this.running) return 0;
    this.running = true;
    let sent = 0;
    try {
      const { store, notifier, logger, timezone } = this.options;
      const now = (this.options.now ?? (() => new Date()))();
      store.pending.expireOld();

      for (const reminder of store.reminders.listDue(now)) {
        const ok = await notifier.send(reminder.ownerMemberId, {
          title: `提醒：${reminder.title}`,
          body: [formatLocal(new Date(reminder.dueAt), timezone), reminder.note]
            .filter(Boolean)
            .join('\n'),
          priority: 4,
          tags: ['bell'],
          ref: { reminderId: reminder.id },
        });
        if (!ok) continue;
        // 服务端推送记录（需求 15.3）：和手机本机闹钟的触发回报共用一个去重键
        store.reminderFires.record(
          { householdId: reminder.householdId, memberId: reminder.ownerMemberId },
          `rem:${reminder.id}:${Date.parse(reminder.dueAt)}`,
          reminder.dueAt,
          'server',
        );
        const next = nextOccurrence(new Date(reminder.dueAt), reminder.repeat, now, timezone);
        store.reminders.markNotified(
          { householdId: reminder.householdId, memberId: reminder.ownerMemberId },
          reminder.id,
          next ? { dueAt: next } : null,
        );
        store.audit.write({
          householdId: reminder.householdId,
          memberId: reminder.ownerMemberId,
          actor: 'system',
          action: 'reminder.notified',
          decision: 'ok',
          target: reminder.id,
        });
        sent++;
        logger.debug({ reminder: reminder.id }, '已推送提醒');
      }
    } catch (err) {
      this.options.logger.error({ err: errorMessage(err) }, '提醒调度失败');
    }
    try {
      await this.options.extraTick?.();
    } catch (err) {
      this.options.logger.error({ err: errorMessage(err) }, '主动引擎调度失败');
    } finally {
      this.running = false;
    }
    return sent;
  }
}
