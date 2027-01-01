import type { Logger } from '@hearth/core';
import { errorMessage, formatLocal } from '@hearth/core';
import type { Notification, Notifier } from '@hearth/notify';
import type { DeadlineStage, Matter, Scope, Store } from '@hearth/store';

/**
 * 截止兜底（docs/TAKEOVER.md 3.4、待办 B4）：
 * 有硬截止（deadline_at）的事务，在截止前 7 天、3 天、1 天和到点时，无论谁在办、什么档位，都直接推送给主人。
 *
 * 设计约束：
 * - 不依赖大模型：模型挂了也照常到达，这是“不漏”的底线；
 * - 不经打扰预算：截止提醒是兜底，不能被每日上限挤掉（免打扰时段仍由推送通道处理）；
 * - 每个节点只推一次（deadline_alert 表 + INSERT OR IGNORE），推送失败下一轮重试；
 * - 只推最紧的一个节点：服务停了几天再启动，不会把 7d/3d/1d 一次全补发。
 */

const DAY = 86_400_000;

/** 节点按“距截止的提前量”从远到近排列 */
const STAGES: ReadonlyArray<{ stage: DeadlineStage; leadMs: number }> = [
  { stage: '7d', leadMs: 7 * DAY },
  { stage: '3d', leadMs: 3 * DAY },
  { stage: '1d', leadMs: 1 * DAY },
  { stage: 'due', leadMs: 0 },
];

/** 已到的最紧节点；还没进入 7 天窗口时返回 undefined。 */
export function currentStage(deadline: Date, now: Date): DeadlineStage | undefined {
  const remaining = deadline.getTime() - now.getTime();
  let hit: DeadlineStage | undefined;
  for (const s of STAGES) if (remaining <= s.leadMs) hit = s.stage;
  return hit;
}

/** 推送内容：一句话说清是什么事、还剩多久、现在谁在办。 */
export function deadlineNotification(
  matter: Pick<Matter, 'id' | 'title' | 'assignee' | 'phase' | 'nextAction' | 'waitingOn'>,
  stage: DeadlineStage,
  deadline: Date,
  timezone: string,
): Notification {
  const when = formatLocal(deadline, timezone);
  const head =
    stage === 'due'
      ? `已到截止：${matter.title}`
      : `还剩${stage === '7d' ? ' 7 ' : stage === '3d' ? ' 3 ' : ' 1 '}天：${matter.title}`;
  const who =
    matter.assignee === 'steward'
      ? matter.phase === 'decide'
        ? '管家在等你做决定'
        : matter.phase === 'waiting'
          ? `管家在跟进，正在等${matter.waitingOn ?? '对方'}回复`
          : '管家在办'
      : '目前由你负责';
  const next = matter.nextAction ? `下一步：${matter.nextAction}` : undefined;
  return {
    title: head,
    body: [`截止 ${when}`, who, next].filter(Boolean).join('\n'),
    // 越近越高：7 天普通，3 天较高，1 天和到点最高
    priority: stage === '7d' ? 3 : stage === '3d' ? 4 : 5,
    tags: ['hourglass'],
    ref: { matterId: matter.id },
  };
}

export interface DeadlineGuardOptions {
  store: Store;
  notifier: Notifier;
  logger: Logger;
  timezone: string;
  now?: () => Date;
  /** E4：推送成功后的候选池记账钩子（不影响提醒本身，异常由调用处捕获）。 */
  onAlert?: (scope: Scope, matter: Matter, stage: DeadlineStage) => void;
}

export class DeadlineGuard {
  constructor(private readonly options: DeadlineGuardOptions) {}

  /** 扫描一轮，返回本轮发出的提醒数。 */
  async tick(): Promise<number> {
    const { store, notifier, logger, timezone } = this.options;
    const now = (this.options.now ?? (() => new Date()))();
    const horizon = new Date(now.getTime() + 7 * DAY).toISOString();
    let sent = 0;
    for (const matter of store.matters.withDeadlineBefore(horizon)) {
      if (!matter.deadlineAt) continue;
      const deadline = new Date(matter.deadlineAt);
      if (Number.isNaN(deadline.getTime())) continue;
      const stage = currentStage(deadline, now);
      if (!stage) continue;
      try {
        // 先推送、成功后再记账：失败下一轮重试
        if (this.alreadySent(matter.id, stage)) continue;
        const ok = await notifier.send(
          matter.ownerMemberId,
          deadlineNotification(matter, stage, deadline, timezone),
        );
        if (!ok) continue;
        store.reminderFires.record(
          { householdId: matter.householdId, memberId: matter.ownerMemberId },
          `mat:${matter.id}:${stage}`,
          matter.deadlineAt,
          'server',
        );
        // 比当前更早的节点一并标记，避免之后补发
        for (const s of STAGES) {
          store.matters.markDeadlineAlert(matter.id, s.stage, now.toISOString());
          if (s.stage === stage) break;
        }
        const scope = { householdId: matter.householdId, memberId: matter.ownerMemberId };
        store.matters.addEvent(scope, matter.id, {
          actor: 'system',
          kind: 'deadline.alert',
          summary: `截止提醒（${stage}）已推送`,
          data: { stage },
        });
        store.audit.write({
          householdId: matter.householdId,
          memberId: matter.ownerMemberId,
          actor: 'system',
          action: 'matter.deadline_alert',
          decision: 'ok',
          target: matter.id,
          detail: { stage },
        });
        try {
          this.options.onAlert?.(scope, matter, stage);
        } catch (err) {
          logger.warn({ err: errorMessage(err) }, '候选池记账失败（不影响提醒）');
        }
        sent++;
      } catch (err) {
        logger.error({ matter: matter.id, err: errorMessage(err) }, '截止提醒失败');
      }
    }
    return sent;
  }

  private alreadySent(matterId: string, stage: DeadlineStage): boolean {
    return this.options.store.matters.hasDeadlineAlert(matterId, stage);
  }
}
