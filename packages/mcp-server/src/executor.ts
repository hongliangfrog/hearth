import type { Logger, Origin } from '@hearth/core';
import { HearthError, errorMessage, isHearthError, sanitizeText } from '@hearth/core';
import type { AutonomyLevel, Decision, PolicyEngine } from '@hearth/policy';
import type { PendingAction, Store } from '@hearth/store';
import { z } from 'zod';
import { CallBudget, overLimitText } from './call-budget.js';
import { pendingKey } from './pending-key.js';
import { verifyWrite } from './verify.js';
import type {
  AgentServices,
  ButlerToolServices,
  EmbeddingService,
  ToolContext,
  ToolDef,
  ToolResult,
} from './tool.js';

export interface CallerIdentity {
  householdId: string;
  memberId: string;
  engineId: string | null;
  origin: Origin;
  /** 所在会话（可选；决策门禁与幂等键用） */
  conversationId?: string;
  /** 幂等键（引擎按 会话/轮次/调用序号 生成）；同键重复调用只执行一次 */
  idempotencyKey?: string;
  /** 计数键（需求 7.5）：同一轮 / 同一步共用一个键；未提供时不限次（如 CLI、测试） */
  budgetKey?: string;
  /** 后台任务用 30 次的额度，交互对话用 12 次 */
  background?: boolean;
}

/** 目标宪章的自主程度解析：返回 undefined 表示宪章没有约定 */
export type AutonomyResolver = (
  tool: string,
  args: Record<string, unknown>,
) => 'auto' | 'suggest' | 'human' | undefined;

/**
 * 放手档位来源（需求 12）：按工具推导类别，取生效档位；并在主人确认 / 撤销时记录统计。
 * 由启动代码注入（依赖 store 与目标宪章），执行器本身不关心档位怎么算。
 */
export interface AutonomyProvider {
  /** 这次调用的生效档位（已取各层最小值）与该类对外动作被原样批准过的次数 */
  resolve(
    caller: { householdId: string; memberId: string },
    tool: Pick<ToolDef, 'name' | 'domain'>,
    args: Record<string, unknown>,
  ): { level: AutonomyLevel; approvedBefore: number } | undefined;
  /** 主人对待确认操作做出决定：asIs 表示原样批准 */
  onDecision?(
    caller: { householdId: string; memberId: string },
    tool: Pick<ToolDef, 'name' | 'domain'>,
    outcome: 'approved_as_is' | 'edited_or_rejected',
  ): void;
}

/** 实际执行工具的结果 */
export type RunOutcome =
  | { status: 'ok'; result: ToolResult }
  | { status: 'error'; text: string; code: string };

export type ExecuteOutcome =
  | RunOutcome
  | { status: 'pending_confirmation'; pending: PendingAction; text: string }
  | { status: 'denied' | 'handoff'; text: string };

/**
 * 工具执行管线（与 MCP 协议无关，便于测试和复用）：
 *   参数校验 → PolicyEngine 决策 → 执行 / 生成待确认 / 拒绝 → 审计
 */
/**
 * 守门员（docs/BENCHMARK_MUSE.md M3）：对管家自主发起的操作做一次独立复核。
 * 返回 ok=false 时，操作转为待主人确认。
 */
export interface Guardian {
  review(input: {
    tool: string;
    title: string;
    description: string;
    args: Record<string, unknown>;
    caller: CallerIdentity;
  }): Promise<{ ok: boolean; reason: string }>;
}

/** 哪些操作需要复核：非主人直接发起，且操作手机、影响他人或不可撤销。导出供测试。 */
export function needsReview(
  tool: Pick<ToolDef, 'name' | 'risk' | 'external' | 'reversible'>,
  caller: Pick<CallerIdentity, 'origin'>,
): boolean {
  if (caller.origin === 'user') return false;
  if (tool.risk === 'read') return false;
  return tool.external || !tool.reversible || tool.name.startsWith('device_');
}

/**
 * 哪些写操作必须先有决策说明（需求 27.2）：对外发出、或不可撤销。
 * 手机能力里只有“起草 / 打开页面”这类对外动作需要；设闹钟、写日历不需要。导出供测试。
 */
export function requiresDecisionMemo(
  tool: Pick<ToolDef, 'name' | 'risk' | 'external' | 'reversible'>,
): boolean {
  if (tool.risk === 'read') return false;
  if (tool.name === 'decision_memo') return false;
  if (tool.name.startsWith('device_')) return /^device_(draft|open|ui_act)/.test(tool.name);
  return tool.external || !tool.reversible || tool.risk === 'destructive';
}

/** 按调用者动态生成的工具（手机能力，docs/STEWARD.md 第 4 节）。 */
export type DynamicTools = (caller: {
  householdId: string;
  memberId: string;
}) => readonly ToolDef[];

export class ToolExecutor {
  private readonly byName: Map<string, ToolDef>;
  private dynamic: DynamicTools = () => [];

  /** 注入动态工具来源（设备能力清单 + 授权）。 */
  setDynamicTools(fn: DynamicTools): void {
    this.dynamic = fn;
  }

  /** 这位调用者可见的全部工具：静态工具 + 已授权的手机能力。 */
  toolsFor(caller: { householdId: string; memberId: string }): readonly ToolDef[] {
    return [...this.byName.values(), ...this.dynamic(caller)];
  }

  private resolve(
    name: string,
    caller: { householdId: string; memberId: string },
  ): ToolDef | undefined {
    return this.byName.get(name) ?? this.dynamic(caller).find((t) => t.name === name);
  }

  constructor(
    tools: readonly ToolDef[],
    private readonly deps: {
      store: Store;
      policy: PolicyEngine;
      logger: Logger;
      timezone: string;
      now?: () => Date;
      butler?: ButlerToolServices;
      embeddings?: EmbeddingService;
      guardian?: Guardian;
      /** 目标宪章的自主程度解析（写操作才调用）；不注入时按默认规则 */
      autonomy?: AutonomyResolver;
      /** 智能体扩展服务（搜索等） */
      services?: AgentServices;
    },
  ) {
    this.byName = new Map(tools.map((t) => [t.name, t]));
  }

  /** 注入管家服务（管家服务依赖目标系统与主动引擎，创建晚于执行器）。 */
  setButler(butler: ButlerToolServices): void {
    this.deps.butler = butler;
  }

  /** 注入目标宪章的自主程度解析（目标服务创建晚于执行器）。 */
  setAutonomy(fn: AutonomyResolver): void {
    this.deps.autonomy = fn;
  }

  get tools(): readonly ToolDef[] {
    return [...this.byName.values()];
  }

  private context(caller: CallerIdentity): ToolContext {
    return {
      ...caller,
      timezone: this.deps.timezone,
      store: this.deps.store,
      logger: this.deps.logger,
      now: this.deps.now ?? (() => new Date()),
      butler: this.deps.butler,
      embeddings: this.deps.embeddings,
      conversationId: caller.conversationId,
      services: this.deps.services,
    };
  }

  /** 注入智能体扩展服务（搜索提供方、剧本服务等）。合并写入，后注入的不会冲掉已有的。 */
  setServices(services: AgentServices): void {
    this.deps.services = { ...this.deps.services, ...services };
  }

  private readonly budget = new CallBudget();

  /**
   * 本轮（同 budgetKey）已经处理过的工具名：真正执行成功，或已成立待确认。
   * 用于记忆策略兜底（R06 M0）：同一轮里已经走通过 memory_replace，就不再让
   * memory_save 另存一条否定旧值的记忆（memory_replace 一律先转待确认，
   * 只记“执行成功”永远记不上，兜底会形同虚设）。
   * 最多留 500 个轮次键，超出时清除最早的那个。
   */
  private readonly roundTools = new Map<string, Set<string>>();

  private noteRoundTool(budgetKey: string | undefined, tool: string): void {
    if (!budgetKey) return;
    let set = this.roundTools.get(budgetKey);
    if (!set) {
      set = new Set<string>();
      this.roundTools.set(budgetKey, set);
      if (this.roundTools.size > 500) {
        const oldest = this.roundTools.keys().next();
        if (!oldest.done) this.roundTools.delete(oldest.value);
      }
    }
    set.add(tool);
  }

  private ranInRound(budgetKey: string, tool: string): boolean {
    return this.roundTools.get(budgetKey)?.has(tool) === true;
  }

  /** 主人说"继续"后放行：清零这一轮 / 这一步的计数。 */
  resetBudget(key: string): void {
    this.budget.reset(key);
  }

  private isIdempotentReplay(tool: ToolDef, caller: CallerIdentity): boolean {
    if (!caller.idempotencyKey || tool.risk === 'read') return false;
    return !!this.deps.store.idempotency.get(
      `${caller.householdId}:${caller.idempotencyKey}:${tool.name}`,
    );
  }

  /** 注入文本向量服务（语义记忆）。 */
  setEmbeddings(service: EmbeddingService): void {
    this.deps.embeddings = service;
  }

  async execute(name: string, rawArgs: unknown, caller: CallerIdentity): Promise<ExecuteOutcome> {
    const tool = this.resolve(name, caller);
    if (!tool) return { status: 'error', code: 'unknown_tool', text: `未知工具：${name}` };

    // 记忆策略兜底（R06 M0 / 缺陷 6）：本轮已经更正过这条记忆，就不再另存一条。
    if (name === 'memory_save' && caller.budgetKey && this.ranInRound(caller.budgetKey, 'memory_replace')) {
      return { status: 'ok', result: { text: '本轮已更正过这条记忆，不再另存。' } };
    }

    const parsed = z
      .object(tool.input)
      .strict()
      .safeParse(rawArgs ?? {});
    if (!parsed.success) {
      const issues = parsed.error.issues
        .map((i) => `${i.path.join('.') || '参数'}：${i.message}`)
        .join('；');
      return { status: 'error', code: 'invalid_arguments', text: `参数不正确：${issues}` };
    }
    const args = parsed.data;
    const ctx = this.context(caller);

    // 调用次数上限（需求 7.5）：超限暂停并请示主人。幂等重放不计数（下面先查幂等）
    if (caller.budgetKey && !this.isIdempotentReplay(tool, caller)) {
      const kind = caller.background ? 'background' : 'turn';
      const r = this.budget.take(caller.budgetKey, kind);
      if (!r.ok) {
        this.deps.store.audit.write({
          householdId: caller.householdId,
          memberId: caller.memberId,
          actor: caller.engineId ? `engine:${caller.engineId}` : `member:${caller.memberId}`,
          action: `tool.${tool.name}`,
          decision: 'call_limit',
          detail: { used: r.used, limit: r.limit, kind },
        });
        return { status: 'error', code: 'call_limit', text: overLimitText(kind, r.limit) };
      }
    }

    // 幂等（需求 11.2）：写操作同一幂等键只执行一次，重放直接返回首次结果
    if (caller.idempotencyKey && tool.risk !== 'read') {
      const key = `${caller.householdId}:${caller.idempotencyKey}:${tool.name}`;
      const prior = this.deps.store.idempotency.get(key);
      if (prior) return prior.result as ExecuteOutcome;
      const outcome = await this.decideAndRun(tool, args, ctx, caller);
      if (outcome.status === 'ok' || outcome.status === 'pending_confirmation')
        this.deps.store.idempotency.put(caller.householdId, key, tool.name, outcome);
      return outcome;
    }
    return this.decideAndRun(tool, args, ctx, caller);
  }

  private async decideAndRun(
    tool: ToolDef,
    args: Record<string, unknown>,
    ctx: ToolContext,
    caller: CallerIdentity,
  ): Promise<ExecuteOutcome> {
    // 来源降权（需求 13.1）：由外部内容触发、且会影响他人 / 对外 / 不可撤销的写操作，一律请主人确认
    // memory_replace 会改掉已有的事实：只能由"主人确认过的冲突"触发（executeApproved 走 origin=user），
    // 模型自己直接调用一律先请主人确认
    const demoted =
      (caller.origin === 'untrusted_content' &&
        tool.risk !== 'read' &&
        (tool.external || !tool.reversible || tool.risk === 'destructive')) ||
      tool.name === 'memory_replace';

    // 决策先于写入（需求 27.2）：对外 / 不可撤销的写操作，本会话 30 分钟内要先有一份决策说明
    if (
      requiresDecisionMemo(tool) &&
      caller.origin !== 'user' &&
      caller.conversationId &&
      !this.deps.store.memos.hasRecentInConversation(
        { householdId: caller.householdId, memberId: caller.memberId },
        caller.conversationId,
        30 * 60_000,
      )
    ) {
      return {
        status: 'error',
        code: 'decision_memo_required',
        text: '这是对外或不可撤销的操作。请先用 decision_memo 写清目标、选项、推荐与理由，再执行。',
      };
    }

    const decision: Decision = demoted
      ? { kind: 'confirm', rule: 'origin.untrusted', reason: '这件事是由外部内容（短信、网页、截图）引出的，需要你确认后再做' }
      : this.deps.policy.decide({
      memberId: caller.memberId,
      origin: caller.origin,
      domain: tool.domain,
      action: tool.name,
      risk: tool.risk,
      external: tool.external,
      reversible: tool.reversible,
      autonomy:
        tool.risk === 'read'
          ? undefined
          : this.deps.autonomy?.(tool.name, args as Record<string, unknown>),
      ...(tool.risk === 'read' ? {} : this.levelFor(caller, tool, args)),
    });

    const auditBase = {
      householdId: caller.householdId,
      memberId: caller.memberId,
      actor: caller.engineId ? `engine:${caller.engineId}` : `member:${caller.memberId}`,
      action: `tool.${tool.name}`,
      detail: { rule: decision.rule, origin: caller.origin },
    };

    switch (decision.kind) {
      case 'deny':
      case 'handoff':
        this.deps.store.audit.write({ ...auditBase, decision: decision.kind });
        return { status: decision.kind === 'deny' ? 'denied' : 'handoff', text: decision.reason };

      case 'confirm': {
        const preview = tool.preview
          ? tool.preview(args, ctx)
          : `${tool.title}：${JSON.stringify(args)}`;
        const pending = this.createPending(caller, tool, args, preview, decision.reason);
        this.noteRoundTool(caller.budgetKey, tool.name);
        this.deps.store.audit.write({ ...auditBase, decision: 'confirm', target: pending.id });
        return {
          status: 'pending_confirmation',
          pending,
          text:
            `这个操作需要用户确认，尚未执行。\n操作：${preview}\n原因：${decision.reason}\n确认编号：${pending.id}\n` +
            '请告诉用户：已提交确认请求，请在 Hearth 的“待我处理”中确认（或执行 `hearthd confirm` 命令）。不要重复调用本工具。',
        };
      }

      case 'allow': {
        // 守门员复核（docs/BENCHMARK_MUSE.md M3）：不是主人直接发起、且会影响手机或他人的操作，
        // 由独立的一次模型调用复核；不通过就转为待主人确认，而不是直接执行
        if (this.deps.guardian && needsReview(tool, caller)) {
          const verdict = await this.deps.guardian
            .review({
              tool: tool.name,
              title: tool.title,
              description: tool.description,
              args,
              caller,
            })
            .catch(() => ({ ok: false, reason: '复核服务暂时不可用，先请主人确认' }));
          if (!verdict.ok) {
            const preview = tool.preview
              ? tool.preview(args, ctx)
              : `${tool.title}：${JSON.stringify(args)}`;
            const pending = this.createPending(
              caller,
              tool,
              args,
              preview,
              `守门员复核：${verdict.reason}`,
            );
            this.deps.store.audit.write({
              ...auditBase,
              decision: 'guardian_hold',
              target: pending.id,
              detail: { ...auditBase.detail, reason: verdict.reason },
            });
            return {
              status: 'pending_confirmation',
              pending,
              text: `这个操作没有通过复核，已转给主人确认，暂未执行。\n原因：${verdict.reason}\n确认编号：${pending.id}\n不要重复调用本工具。`,
            };
          }
        }
        const outcome = await this.run(tool, args, ctx, auditBase);
        if (outcome.status === 'ok') this.noteRoundTool(caller.budgetKey, tool.name);
        return outcome;
      }
    }
  }

  /**
   * 待确认去重（R06 M0 / 缺陷 2）：同一成员、同一工具、同一语义键已有待确认时，
   * 更新那一条的参数与预览并复用它，不再新建第二条。
   */
  private createPending(
    caller: CallerIdentity,
    tool: ToolDef,
    args: Record<string, unknown>,
    preview: string,
    reason: string,
  ): PendingAction {
    // preview 是给主人看的（待确认卡上展示），存之前先净化；模型侧的 text 仍用原串带编号。
    const cleanPreview = sanitizeText(preview);
    const key = pendingKey(tool.name, args, this.deps.timezone);
    if (key) {
      const open = this.deps.store.pending.findOpenByKey(
        caller.householdId,
        caller.memberId,
        tool.name,
        key,
      );
      if (open) {
        this.deps.logger.info({ pending: open.id, tool: tool.name, key }, '待确认已存在，更新不重建');
        return this.deps.store.pending.refresh(open.id, args, cleanPreview) ?? open;
      }
    }
    return this.deps.store.pending.create({
      householdId: caller.householdId,
      memberId: caller.memberId,
      engineId: caller.engineId,
      tool: tool.name,
      args,
      preview: cleanPreview,
      reason,
      dedupeKey: key,
    });
  }

  /** 注入守门员（独立复核自主操作）。 */
  setGuardian(guardian: Guardian): void {
    this.deps.guardian = guardian;
  }

  private autonomyProvider: AutonomyProvider | undefined;

  /** 注入放手档位来源（六档）。不注入时按原来的默认规则。 */
  setAutonomyProvider(p: AutonomyProvider): void {
    this.autonomyProvider = p;
  }

  private levelFor(
    caller: CallerIdentity,
    tool: ToolDef,
    args: Record<string, unknown>,
  ): { level?: AutonomyLevel; approvedBefore?: number } {
    const r = this.autonomyProvider?.resolve(
      { householdId: caller.householdId, memberId: caller.memberId },
      tool,
      args,
    );
    return r ? { level: r.level, approvedBefore: r.approvedBefore } : {};
  }

  /**
   * 执行已被用户批准的待确认操作。claim 保证同一确认只执行一次；
   * 执行时使用原请求者的身份，用户只能确认自己名下的操作。
   */
  async executeApproved(
    householdId: string,
    pendingId: string,
    approverMemberId: string,
  ): Promise<RunOutcome> {
    const pending = this.deps.store.pending.get(householdId, pendingId);
    if (!pending) throw new HearthError('not_found', '确认请求不存在', 404);
    if (pending.memberId !== approverMemberId)
      throw new HearthError('forbidden', '只能确认自己的操作', 403);
    if (!this.deps.store.pending.claim(householdId, pendingId, 'approved')) {
      throw new HearthError('conflict', '确认请求已处理或已过期', 409);
    }
    const tool = this.resolve(pending.tool, { householdId, memberId: pending.memberId });
    if (!tool) {
      this.deps.store.pending.setResult(pendingId, 'failed', { error: 'unknown_tool' });
      throw new HearthError('unknown_tool', `工具 ${pending.tool} 已不存在`, 410);
    }
    const parsed = z.object(tool.input).strict().safeParse(pending.args);
    if (!parsed.success) {
      this.deps.store.pending.setResult(pendingId, 'failed', { error: 'invalid_arguments' });
      throw new HearthError('invalid_arguments', '确认请求的参数已失效', 422);
    }

    const ctx = this.context({
      householdId,
      memberId: pending.memberId,
      engineId: pending.engineId,
      origin: 'user',
    });
    const outcome = await this.run(tool, parsed.data, ctx, {
      householdId,
      memberId: pending.memberId,
      actor: `member:${approverMemberId}`,
      action: `tool.${tool.name}`,
      detail: { rule: 'user.approved', pendingId },
    });
    // 放手档位统计（需求 12.3）：参数和提交时一致才算"原样"确认
    this.autonomyProvider?.onDecision?.(
      { householdId, memberId: pending.memberId },
      tool,
      outcome.status === 'ok' ? 'approved_as_is' : 'edited_or_rejected',
    );
    this.deps.store.pending.setResult(
      pendingId,
      outcome.status === 'ok' ? 'approved' : 'failed',
      outcome.status === 'ok'
        ? (outcome.result.data ?? { text: outcome.result.text })
        : { error: outcome.status },
    );
    return outcome;
  }

  reject(householdId: string, pendingId: string, memberId: string): void {
    const pending = this.deps.store.pending.get(householdId, pendingId);
    if (!pending) throw new HearthError('not_found', '确认请求不存在', 404);
    if (pending.memberId !== memberId)
      throw new HearthError('forbidden', '只能处理自己的操作', 403);
    if (!this.deps.store.pending.claim(householdId, pendingId, 'rejected')) {
      throw new HearthError('conflict', '确认请求已处理或已过期', 409);
    }
    const rejectedTool = this.byName.get(pending.tool);
    if (rejectedTool) {
      this.autonomyProvider?.onDecision?.({ householdId, memberId }, rejectedTool, 'edited_or_rejected');
    }
    this.deps.store.audit.write({
      householdId,
      memberId,
      actor: `member:${memberId}`,
      action: `confirmation.rejected`,
      target: pendingId,
      decision: 'rejected',
      detail: { tool: pending.tool },
    });
  }

  private async run(
    tool: ToolDef,
    args: Record<string, unknown>,
    ctx: ToolContext,
    auditBase: {
      householdId: string;
      memberId: string;
      actor: string;
      action: string;
      detail: Record<string, unknown>;
    },
  ): Promise<RunOutcome> {
    const started = Date.now();
    try {
      const result = await tool.run(args, ctx);
      // 写后回读校验（需求 11.1）：确认存储里真的有这条数据，对不上就如实报失败，不让模型"声称已做"
      const check = await verifyWrite(tool, args, result, ctx);
      if (!check.ok) {
        this.deps.store.audit.write({
          ...auditBase,
          decision: 'verify_failed',
          durationMs: Date.now() - started,
          detail: { ...auditBase.detail, reason: check.reason },
        });
        return {
          status: 'error',
          code: 'verify_failed',
          text: `操作没有真正生效（${check.reason}）。请不要告诉主人已经做好，可以重试一次，仍不行就如实说明。`,
        };
      }
      this.deps.store.audit.write({
        ...auditBase,
        decision: 'ok',
        durationMs: Date.now() - started,
        ...('error' in check && check.error
          ? { detail: { ...auditBase.detail, verifyError: check.error } }
          : {}),
      });
      return { status: 'ok', result };
    } catch (err) {
      const code = isHearthError(err) ? err.code : 'tool_failed';
      this.deps.store.audit.write({
        ...auditBase,
        decision: 'error',
        durationMs: Date.now() - started,
        detail: { ...auditBase.detail, code },
      });
      if (!isHearthError(err))
        this.deps.logger.error({ tool: tool.name, err: errorMessage(err) }, '工具执行失败');
      // 业务错误（如时间格式不对）把说明返回给模型，便于它修正后重试；内部错误不暴露细节
      return {
        status: 'error',
        code,
        text: isHearthError(err) && err.status < 500 ? err.message : '工具执行失败，请稍后再试',
      };
    }
  }
}
