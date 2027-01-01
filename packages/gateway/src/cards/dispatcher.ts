import type { Card, CardActionDo, CardToolName } from '@hearth/core';
import { CARD_TOOL_WHITELIST, sanitizeText } from '@hearth/core';
import type { Scope } from '@hearth/store';
import type { AppContext } from '../context.js';
import { cardFingerprint } from './service.js';

/*
 * ActionDispatcher（R06 M3，SPEC §3.4 / §10.4）：卡片按钮是数据不是文字，主人点一下由这里确定性地执行。
 *
 * 六个 kind 各走一条路：
 *   tool   白名单内的写工具，走 MCP 执行器（含策略 / 待确认 / 审计），幂等键 card:id:index；
 *   batch  顺序执行多个 tool，一个失败不回滚其他，汇总；
 *   deep   建后台任务（照 routes/mind.ts 的 delegate），路由到 deep 引擎，完成后再出卡；
 *   ask    不执行，把这句话回给客户端，由手机打开聊天以主人身份发送；
 *   dismiss 写 card_mute 静默 + 卡片收起；
 *   open   只回导航目标，手机内跳转。
 *
 * 幂等：同一按钮重复点，工具层靠 idempotencyKey 不重复执行；这里再靠"卡已 done 直接回上次结果"兜一层。
 */

/** 一次按钮执行的结果（路由原样转给手机）。 */
export interface DispatchResult {
  ok: boolean;
  /** 回写给卡片 / 展示的一句话（已在此处生成，落库到 card.result） */
  result: string;
  /** 可撤销项的管家日志 ID（tool/batch 成功时收集） */
  undo?: string[];
  /** deep：后台任务 ID */
  taskId?: string;
  /** ask：要替主人发到聊天的话 */
  prompt?: string;
  /** open / advise：手机内导航目标（advise 额外带建议页与绑定会话 ID） */
  open?: { target: string; id?: string; adviceId?: string; conversationId?: string };
}

/** 单个工具动作的归一结果。 */
interface ToolRun {
  ok: boolean;
  text: string;
  undo?: string;
}

/** 单个 tool 调用（tool 动作与 batch 的每一项同构）。 */
interface ToolCall {
  name: string;
  args: Record<string, unknown>;
}

export class ActionDispatcher {
  constructor(private readonly ctx: AppContext) {}

  /**
   * 执行卡片上第 index 个按钮。card 由路由按 scope 取出后传入（已保证属于当前主人）。
   * 一张卡 done 之后再点同一按钮直接回上次结果，绝不重复执行。
   */
  async run(scope: Scope, tokenId: string, card: Card, index: number): Promise<DispatchResult> {
    if (card.status === 'done') {
      return { ok: true, result: card.result ?? '已办' };
    }
    const action = card.actions[index];
    if (!action) throw new Error('卡片没有这个按钮');

    const out = await this.dispatch(scope, tokenId, card, index, action.do, action.label);
    // 回写状态：tool/batch/deep 算"办过了"→ done；dismiss → dismissed；ask/open 纯跳转，保持原状。
    const done = out.ok && (action.do.kind === 'tool' || action.do.kind === 'batch' || action.do.kind === 'deep');
    if (done) this.ctx.store.cards.setStatus(scope, card.id, 'done', out.result);

    this.ctx.store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'card.action',
      decision: out.ok ? 'ok' : 'error',
      target: card.id,
      detail: { index, kind: action.do.kind, result: out.result, tokenId },
    });
    return out;
  }

  private async dispatch(
    scope: Scope,
    tokenId: string,
    card: Card,
    index: number,
    doIt: CardActionDo,
    label: string,
  ): Promise<DispatchResult> {
    switch (doIt.kind) {
      case 'tool': {
        const r = await this.runDo(doIt, scope, `card:${card.id}:${index}`);
        return { ok: r.ok, result: r.text, undo: r.undo ? [r.undo] : undefined };
      }
      case 'batch': {
        const undo: string[] = [];
        let okCount = 0;
        const fails: string[] = [];
        for (const [i, tc] of doIt.items.entries()) {
          const r = await this.runDo(tc, scope, `card:${card.id}:${index}:${String(i)}`);
          if (r.ok) {
            okCount++;
            if (r.undo) undo.push(r.undo);
          } else fails.push(r.text);
        }
        const result = fails.length
          ? `已排好 ${okCount} 条，${fails.length} 条没成：${fails.join('；')}`
          : `已排好 ${okCount} 条`;
        return { ok: okCount > 0, result, undo: undo.length ? undo : undefined };
      }
      case 'deep': {
        const prompt =
          `（主人在卡片「${card.headline}」上点了「${label}」）\n${doIt.goal}\n` +
          '做完后用 card_present 出一张结果卡（surface=today）。';
        const engineId = this.ctx.taskEngine();
        const conv = this.ctx.store.conversations.create(scope, engineId, `任务：${card.headline}`.slice(0, 40));
        const task = this.ctx.store.tasks.create(scope, {
          engineId,
          conversationId: conv.id,
          title: `深挖：${card.headline}`.slice(0, 40),
          prompt,
        });
        this.ctx.store.audit.write({
          householdId: scope.householdId,
          memberId: scope.memberId,
          actor: `member:${scope.memberId}`,
          action: 'task.create',
          decision: 'ok',
          target: task.id,
          detail: { engine: engineId, via: 'card', tokenId },
        });
        this.ctx.tasks.pump();
        return { ok: true, result: '正在算，好了告诉你', taskId: task.id };
      }
      case 'ask':
        return { ok: true, result: '', prompt: doIt.prompt };
      case 'dismiss': {
        const now = new Date();
        const untilAt = doIt.mute === '24h' ? new Date(now.getTime() + 24 * 3600_000).toISOString() : null;
        const fingerprint = doIt.mute === 'until_change' ? cardFingerprint(card) : null;
        this.ctx.store.cards.mute(scope, card.topic, doIt.mute, untilAt, fingerprint);
        this.ctx.store.cards.setStatus(scope, card.id, 'dismissed', '已收起');
        return { ok: true, result: '卡片已收起' };
      }
      case 'open':
        return { ok: true, result: '', open: { target: doIt.target, id: doIt.id } };
      case 'advise': {
        // M7：卡片上的「专家建议」按钮 → 打开（必要时生成）该对象的建议页。
        if (!this.ctx.advice) return { ok: false, result: '专家建议服务还没准备好，稍后再试' };
        const r = this.ctx.advice.open(scope, doIt.subject, {});
        if (!r.ok) return { ok: false, result: '这件事现在取不到，打不开专家建议' };
        return {
          ok: true,
          result: '',
          open: { target: 'advice', id: r.adviceId, adviceId: r.adviceId, conversationId: r.conversationId },
        };
      }
    }
  }

  /**
   * 执行单个白名单写工具（tool / batch 复用）。public：M4 简报编排里的动作也走这一道。
   * 执行前再查一次白名单（§3.4：硬限制工具永远不能做成按钮），防止库里存着旧数据。
   */
  async runDo(tc: ToolCall, scope: Scope, idemKey: string): Promise<ToolRun> {
    const allowed: readonly CardToolName[] = CARD_TOOL_WHITELIST;
    if (!allowed.includes(tc.name as CardToolName)) {
      return { ok: false, text: `「${tc.name}」不允许做成按钮，请让主人自己在对话里操作` };
    }
    const outcome = await this.ctx.tools.execute(tc.name, tc.args, {
      householdId: scope.householdId,
      memberId: scope.memberId,
      engineId: null,
      origin: 'user',
      idempotencyKey: idemKey,
    });
    switch (outcome.status) {
      // 工具回写给主人的文字可能带内部 ID / 系统标记（如 [mat_xxx]），present 路径净化不到这里，
      // 必须在出风口再过一遍 sanitizeText（SPEC §11：给主人看的文字必净化）。
      case 'ok':
        return { ok: true, text: sanitizeText(outcome.result.text), undo: outcome.result.card?.undo };
      case 'pending_confirmation':
        return { ok: true, text: '已提交，等你确认' };
      case 'error':
      case 'denied':
      case 'handoff':
        return { ok: false, text: sanitizeText(outcome.text) };
    }
  }
}
