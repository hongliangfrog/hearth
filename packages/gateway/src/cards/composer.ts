import { localDayRange, toLocalParts } from '@hearth/core';
import type { Scope } from '@hearth/store';
import type { AppContext } from '../context.js';
import { briefHints } from './hints.js';

/*
 * R06 M4 每日简报编排（SPEC §5、§10.5）。
 *
 * BriefComposer 不自己调模型：到点给每位成员建一个 kind='brief' 的后台任务（复用 TaskRunner，
 * 于是取消、重启续跑、引擎路由全部白得），把「该看什么」写进 prompt + Hearth 预筛线索，
 * 让路由到的引擎用 card_present 产出 3–6 张今日卡片。同一时段（早间/晚间）只建一次。
 */

const HOUR = 60 * 60 * 1000;

/** 到点后这个小时内仍允许补建（服务晚启动不至于整天不简报）。 */
const GRACE_MINUTES = 180;
/** 晚间时段的起点（本地 15:00）；早于它算早间（00:00 起）。 */
const EVENING_START_HOUR = 15;

interface Slot {
  hour: number;
  minute: number;
}

/** 早间 / 晚间（按 slot 落在哪半天判定）。 */
const slotLabel = (slot: Slot): string => (slot.hour < EVENING_START_HOUR ? '早间' : '晚间');

/** 组给引擎的简报指令（SPEC §10.5 prompt）。 */
export function briefPrompt(label: string, date: string, hints: string[]): string {
  const lines = [
    `（每日简报 · ${label} · ${date}）`,
    '请先调用 butler_briefing、finance_query、matter_list、reminder_list、calendar_query、insight_list 了解今天的情况；',
    '需要外部时间窗口（调价、票价、政策、运行图）时用 web_search，并把来源写进 evidence。',
    '然后调用 card_present（surface=today）出 3–6 张卡，按下面六类挑真正有价值的：时间窗口、唯一要定、钱、家人、承诺、健康与居家。',
  ];
  if (hints.length > 0) lines.push('Hearth 预筛线索（仅作提示，需自行核实）：', ...hints.map((h) => `- ${h}`));
  lines.push(
    '每张卡都要有一个能直接执行的按钮。没有值得说的就只出 1 张「今天很干净」的状态卡。最后用一句话总结，不要重复卡片内容。',
  );
  return lines.join('\n');
}

export class BriefComposer {
  constructor(private readonly o: { ctx: AppContext; slots: Slot[]; timezone: string }) {}

  /** 某时段的本日判重起点：早间 = 当天 00:00，晚间 = 当天 15:00（家庭时区）。 */
  private periodStart(now: Date, slot: Slot): Date {
    const day = localDayRange(now, this.o.timezone).start;
    return slot.hour < EVENING_START_HOUR ? day : new Date(day.getTime() + EVENING_START_HOUR * HOUR);
  }

  /** 建一张 brief 后台任务，返回任务 id。 */
  private enqueue(scope: Scope, label: string, at: Date): string {
    const ctx = this.o.ctx;
    const engineId = ctx.taskEngine();
    const date = localDayRange(at, this.o.timezone).label;
    const hints = briefHints(ctx.store, scope, at, this.o.timezone);
    const conversation = ctx.store.conversations.create(scope, engineId, `每日简报 · ${label}`);
    const task = ctx.store.tasks.create(scope, {
      engineId,
      conversationId: conversation.id,
      kind: 'brief',
      title: `每日简报 · ${label}`,
      prompt: briefPrompt(label, date, hints),
      at,
    });
    return task.id;
  }

  /**
   * 调度器每轮调用（SPEC §10.5）：到点且本时段今天还没做过 → 建一个后台任务。
   * 返回本轮为所有成员排入的简报任务数。
   */
  tick(members: Scope[], now: Date): number {
    const p = toLocalParts(now, this.o.timezone);
    const cur = p.hour * 60 + p.minute;
    let n = 0;
    for (const slot of this.o.slots) {
      const at = slot.hour * 60 + slot.minute;
      if (cur < at || cur >= at + GRACE_MINUTES) continue;
      const since = this.periodStart(now, slot);
      const label = slotLabel(slot);
      for (const scope of members) {
        if (this.o.ctx.store.tasks.existsSince(scope, 'brief', since)) continue;
        this.enqueue(scope, label, now);
        n++;
      }
    }
    return n;
  }

  /** 手动触发（CLI / 测试）：立即为该成员排一次简报，返回任务 id。 */
  runNow(scope: Scope): string {
    const now = new Date();
    return this.enqueue(scope, '即时', now);
  }
}
