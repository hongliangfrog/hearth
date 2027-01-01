import type { Logger, Origin } from '@hearth/core';
import { HearthError, StreamSanitizer, errorMessage } from '@hearth/core';
import type { AgentEngine, EngineEvent, EngineRegistry } from '@hearth/engine';
import { turnOutcome } from '@hearth/engine';
import type { Conversation, Store } from '@hearth/store';
import type { ActiveTurns } from './active-turns.js';
import { composeResultCard, isEmptyCard, notificationActions, reconcile } from './result-card.js';
import type { ResultCard, TurnToolCall } from './result-card.js';
import { summarizeContext } from './trace-context.js';
import type { ResultCardPayload } from '@hearth/engine';

/** 结构化情境：按三段返回文本，外部内容已用「资料」标签包裹。 */
export interface StructuredContext {
  v: 1;
  budgetTokens: number;
  usedTokens: number;
  stable: string;
  dynamic: string;
  materials: string;
  memoryIds: string[];
  matterIds: string[];
}

/**
 * 引擎监督需要的两个动作（`EngineSupervisor` 结构上就满足）。
 * 这里只依赖接口，gateway 不在编译期绑定监督器的实现，便于单测传假对象。
 */
export interface EngineSwitcher {
  /** 熔断期内返回备用引擎，否则返回原来那台 */
  pick(engineId: string): AgentEngine;
  /** 本轮结果记账（决定要不要触发熔断 / 解除熔断） */
  report(engineId: string, outcome: 'ok' | 'fail', err?: string): void;
}

export interface ConversationServiceOptions {
  /** 引擎当前使用的模型 ID（用于估算费用）；不提供则不记费用 */
  modelOf?: (engineId: string) => string | null;
  /** 估算费用（元）：model-gateway 的 estimateCostCny 包一层 */
  costOf?: (modelId: string, promptTokens: number, outputTokens: number) => number;
  store: Store;
  engines: EngineRegistry;
  logger: Logger;
  maxHistoryMessages: (engineId: string) => number;
  defaultEngine: () => string;
  /**
   * 组装本轮的情境快照（重点目标、进行中的事、相关记忆……）。
   * 由 bootstrap 注入 @hearth/butler 的 buildContext；这里只依赖函数签名，便于替换上下文策略。
   */
  context: (scope: { householdId: string; memberId: string }, input: string) => string | undefined;
  /**
   * 会话级额外上下文（R06 M7，SPEC §13.6）：专家建议的绑定会话每轮注入「正在讨论」块。
   * 由 bootstrap 注入 `(scope, conversationId) => adviceService?.discussionContext(...)`；不传则不注入。
   */
  extraContext?: (scope: { householdId: string; memberId: string }, conversationId: string) => string | undefined;
  /**
   * 结构化情境（需求 3.2、5.1）：按 stable / dynamic / materials 三段返回，并带预算与引用的 ID。
   * 不提供时 /api/v1/agent/context 只返回旧的纯文本字段。
   */
  contextStructured?: (
    scope: { householdId: string; memberId: string },
    input: string,
  ) => StructuredContext | undefined;
  /** 每轮结束后调用（例如从用户的话里提炼候选记忆）。失败只记日志 */
  afterTurn?: (
    scope: { householdId: string; memberId: string },
    input: string,
    engineId: string,
  ) => void;
  /**
   * 首轮结束后为会话生成短标题（V1）。返回 undefined 时保持默认标题（首句截断）。
   * 在后台执行，不阻塞回复。
   */
  titleFor?: (
    scope: { householdId: string; memberId: string },
    input: string,
    reply: string,
  ) => Promise<string | undefined>;
  /** 正在进行的轮次登记；外部引擎的 MCP 回调据此得到会话、来源和幂等键 */
  turns?: ActiveTurns;
  /**
   * 引擎监督（需求 2.1、2.2）：会话绑定的引擎不变，但每一轮先问过它能不能用；
   * 轮次结束后把成败记进 engine_health。不传则完全不监督（评测台、单测）。
   */
  supervisor?: EngineSwitcher;
}

/**
 * 对话服务：把用户消息交给会话绑定的引擎，转发流式事件，并在 Hearth 中保存完整记录。
 * 每轮对话前注入情境快照，所以即使引擎本身不主动调用工具，也能围绕家庭目标回答。
 */
export class ConversationService {
  constructor(private readonly options: ConversationServiceOptions) {}

  /** 合成结果卡并和审计核对（Property 3）。没有可展示的内容返回 undefined。 */
  private buildResultCard(
    scope: { householdId: string; memberId: string },
    calls: readonly TurnToolCall[],
    sinceIso: string,
  ): ResultCard | undefined {
    if (calls.length === 0) return undefined;
    const audited = this.options.store.audit
      .list(scope.householdId, { action: 'tool.', since: sinceIso, limit: 200 })
      .filter((a) => a.memberId === scope.memberId)
      .map((a) => ({ tool: a.action.replace(/^tool\./, ''), decision: a.decision ?? '' }));
    const card = reconcile(composeResultCard(calls), audited);
    return isEmptyCard(card) ? undefined : card;
  }

  private writeTrace(
    scope: { householdId: string; memberId: string },
    t: {
      conversationId: string;
      engineId: string;
      status: string;
      startedAt: number;
      firstTokenMs: number | null;
      tokens: { input: number; output: number };
      toolCalls: readonly TurnToolCall[];
      context: string | undefined;
      reply: string;
    },
  ): void {
    const issues: Array<{ code: string; detail?: string }> = [];
    for (const c of t.toolCalls) if (!c.ok) issues.push({ code: 'tool_failed', detail: c.tool });
    if (t.status !== 'complete') issues.push({ code: `turn_${t.status}` });
    const card = this.buildResultCard(scope, t.toolCalls, new Date(t.startedAt).toISOString());
    for (const i of card?.issues ?? []) issues.push({ code: 'card_mismatch', detail: i.slice(0, 120) });
    const model = this.options.modelOf?.(t.engineId) ?? null;
    const cost = model && this.options.costOf ? this.options.costOf(model, t.tokens.input, t.tokens.output) : 0;
    this.options.store.traces.add(scope, {
      conversationId: t.conversationId,
      engine: t.engineId,
      model,
      // 上下文组成（各段大小 + 引用的记忆 / 事务 ID），不存原文（需求 5.4）
      context: summarizeContext(t.context),
      calls: t.toolCalls.map((c) => ({ tool: c.tool, ok: c.ok })),
      firstTokenMs: t.firstTokenMs,
      totalMs: Date.now() - t.startedAt,
      status: t.status,
      issues,
      costCny: cost,
      promptTokens: t.tokens.input,
      outputTokens: t.tokens.output,
      resultCard: card,
    });
  }

  /**
   * 「等你决定」推送（需求 11.4）：只有本轮不是主人直接发起（任务、管家醒来）才推——
   * 主人正在屏幕前时不需要一条通知。通知带最多 3 个选项按钮，不打开 App 也能拍板。
   * 推失败不影响本轮回复（收件箱是补充渠道，不是唯一渠道）。
   */
  private announceDecisions(
    scope: { householdId: string; memberId: string },
    card: ResultCard,
    origin: Origin,
  ): void {
    if (origin === 'user' || card.decide.length === 0) return;
    try {
      for (const item of card.decide.slice(0, 2)) {
        const actions = notificationActions(item);
        this.options.store.outbox.push(scope, {
          title: item.title.slice(0, 120),
          body: [item.subtitle, card.next[0]?.text].filter(Boolean).join('\n').slice(0, 600) || '管家在做下去之前想听你一句',
          priority: 4,
          ref: {
            ...(item.pendingId ? { pendingId: item.pendingId } : {}),
            ...(item.matterId ? { matterId: item.matterId } : {}),
            ...(actions.length ? { options: actions } : {}),
          },
        });
      }
    } catch (err) {
      this.options.logger.debug({ err: errorMessage(err) }, '写入待决定收件失败');
    }
  }

  /** 手机上完成的一轮（/turns）也走同样的后处理。 */
  afterExternalTurn(
    scope: { householdId: string; memberId: string },
    input: string,
    engineId: string,
  ): void {
    try {
      this.options.afterTurn?.(scope, input, engineId);
    } catch (err) {
      this.options.logger.warn({ err: errorMessage(err) }, '对话后处理失败');
    }
  }

  /** 情境快照（不在家里运行的智能体通过 /api/v1/agent/context 取用）。 */
  contextFor(scope: { householdId: string; memberId: string }, input: string): string | undefined {
    return this.options.context(scope, input);
  }

  /** 结构化情境（三段 + 预算 + 引用）；没有实现时返回 undefined。 */
  structuredContextFor(
    scope: { householdId: string; memberId: string },
    input: string,
  ): StructuredContext | undefined {
    return this.options.contextStructured?.(scope, input);
  }

  async create(
    scope: { householdId: string; memberId: string },
    engineId?: string,
  ): Promise<Conversation> {
    const engine = await this.options.engines.pickForNewConversation(
      engineId,
      this.options.defaultEngine(),
    );
    return this.options.store.conversations.create(scope, engine.id);
  }

  async *send(
    scope: { householdId: string; memberId: string },
    conversationId: string,
    input: string,
    signal: AbortSignal,
    /**
     * 请求来源：主人发起为 user；管家自主工作（输入里夹带外部内容）为 untrusted_content，
     * 授权模块据此对影响他人、不可撤销的操作要求确认。
     */
    origin: Origin = 'user',
  ): AsyncGenerator<EngineEvent> {
    const { store, engines, logger } = this.options;
    const conversation = store.conversations.get(scope, conversationId);
    if (!conversation) throw new HearthError('not_found', '会话不存在', 404);
    // 会话绑定的引擎不改（需求 2.2）：这一轮绕开它，老会话下一轮自己会回来
    const engine = this.options.supervisor
      ? this.options.supervisor.pick(conversation.engineId)
      : engines.get(conversation.engineId);

    const history = store.conversations
      .recentMessages(conversation.id, this.options.maxHistoryMessages(engine.id))
      .map((m) => ({ role: m.role, content: m.content }));
    const firstTurn = store.conversations.messageCount(conversation.id) === 0;
    store.conversations.appendMessage(conversation.id, 'user', input);

    let reply = '';
    let status: 'complete' | 'error' | 'cancelled' = 'complete';
    const startedAt = Date.now();
    const startedIso = new Date(startedAt).toISOString();
    let firstTokenMs: number | null = null;
    let tokens: { input: number; output: number } = { input: 0, output: 0 };
    const toolCalls: TurnToolCall[] = [];
    const callNames = new Map<string, string>();
    // 呈现卡（R06 M3）：card_present 成功后把落库的那张卡转成 SSE card 事件，一张卡本轮只发一次。
    const presentedCards = new Set<string>();
    const active = this.options.turns?.begin({
      conversationId: conversation.id,
      memberId: scope.memberId,
      householdId: scope.householdId,
      engineId: engine.id,
      origin,
    });
    const extra = this.options.extraContext?.(scope, conversation.id);
    const builtContext = [this.options.context(scope, input), extra].filter(Boolean).join('\n') || undefined;
    // 会话续接（需求 2.3）：引擎那边自己存着历史时，本轮不再重发 `<earlier-conversation>`
    const resumable = engine.capabilities().sessionResume === true;
    // 引擎侧会话 key（通常是 conversation.id，会话重建后可能已换成新 key）；有映射就算续接
    const engineSessionId = resumable
      ? store.engineSessions.get(conversation.id, engine.id)
      : undefined;
    const resumed = resumable && !!engineSessionId;
    let errorCode: string | undefined;
    let errorRetryable = true;
    let errorText = '';
    // 流式净化（R06 M2）：给主人看的 text 增量过 Sanitizer，跨 delta 截断的 ID 由它攥住再放行。
    const san = new StreamSanitizer();

    try {
      for await (const event of engine.send(
        {
          memberId: scope.memberId,
          conversationId: conversation.id,
          origin,
          history,
          input,
          context: builtContext,
          resumed,
          engineSessionId,
        },
        signal,
      )) {
        if (event.type === 'text') {
          const clean = san.push(event.delta);
          if (clean !== '') {
            reply += clean;
            if (firstTokenMs === null && clean.trim() !== '') firstTokenMs = Date.now() - startedAt;
            yield { type: 'text', delta: clean };
          }
          continue;
        }
        if (event.type === 'error') {
          status = 'error';
          errorCode = event.code;
          errorRetryable = event.retryable;
          errorText = event.message;
        }
        if (event.type === 'tool_call') callNames.set(event.id, event.name);
        if (event.type === 'tool_result') {
          const toolName = callNames.get(event.id) ?? 'unknown';
          toolCalls.push({
            callId: event.id,
            tool: toolName,
            ok: event.ok,
            card: event.card,
            summary: event.summary,
          });
          // card_present 落库的卡按 conversationId 回取（引擎与事件里都不携带 Card 对象，跨包只传 cardId）。
          if (toolName === 'card_present' && event.ok) {
            const shown = store.cards.latestForConversation(scope, conversation.id);
            if (shown && !presentedCards.has(shown.id)) {
              presentedCards.add(shown.id);
              yield { type: 'card', card: shown };
            }
          }
        }
        if (event.type === 'done') {
          // done 之前先把攥着的尾巴放干净，保证回复文本完整、且都过了净化。
          const tail = san.flush();
          if (tail !== '') {
            reply += tail;
            yield { type: 'text', delta: tail };
          }
          tokens = { input: event.usage?.inputTokens ?? 0, output: event.usage?.outputTokens ?? 0 };
          // 结果卡在 done 之前发出，客户端收到 done 时卡片已就位（需求 11.3）
          const card = this.buildResultCard(scope, toolCalls, startedIso);
          if (card) {
            yield { type: 'result_card', card: card as ResultCardPayload };
            this.announceDecisions(scope, card, origin);
          }
        }
        yield event;
      }
      // 流结束收尾：正常路径 done 已 flush（carry 为空，这里返回空串）；兜住没收到 done 就结束的异常路径。
      const tailAfterLoop = san.flush();
      if (tailAfterLoop !== '') {
        reply += tailAfterLoop;
        yield { type: 'text', delta: tailAfterLoop };
      }
      if (signal.aborted) status = 'cancelled';
    } catch (err) {
      status = signal.aborted ? 'cancelled' : 'error';
      if (!signal.aborted) {
        logger.error({ engine: engine.id, err: errorMessage(err) }, '对话失败');
        errorCode = 'conversation_failed';
        errorRetryable = true;
        errorText = errorMessage(err);
        yield {
          type: 'error',
          code: 'conversation_failed',
          message: '对话处理失败，请稍后再试',
          retryable: true,
        };
      }
    } finally {
      if (active) this.options.turns?.end(active.turnId);
      // 只保存完整的回复用于后续上下文；失败或取消的回复单独标记，便于排查
      if (reply !== '' || status !== 'complete') {
        store.conversations.appendMessage(conversation.id, 'assistant', reply, status);
      }
      // 每轮轨迹（需求 20.1、5.4）：上下文组成、调用、耗时、费用、问题
      try {
        this.writeTrace(scope, {
          conversationId: conversation.id,
          engineId: engine.id,
          status,
          startedAt,
          firstTokenMs,
          tokens,
          toolCalls,
          context: builtContext,
          reply,
        });
      } catch (err) {
        logger.debug({ err: errorMessage(err) }, '写入轮次轨迹失败');
      }
      // 本轮成败记账（需求 2.1）：主人主动停止不算引擎故障
      const sup = this.options.supervisor;
      if (sup) {
        const outcome = turnOutcome(
          { status, code: errorCode, retryable: errorRetryable },
          signal.aborted,
        );
        if (outcome !== 'ignore') sup.report(engine.id, outcome, errorText || undefined);
      }
      if (status === 'complete') {
        if (resumable) {
          try {
            // 本轮实际生效的引擎会话 key：适配器若重建过，onSessionRebuilt 已把新 key 写入行；
            // 这里读回当前值（可能是新 key）保留，没有映射时（首次建会话）才写 conversation.id。
            const effective =
              store.engineSessions.get(conversation.id, engine.id) ??
              engineSessionId ??
              conversation.id;
            store.engineSessions.set(conversation.id, engine.id, effective);
          } catch (err) {
            logger.debug({ err: errorMessage(err) }, '写入引擎会话映射失败');
          }
        }
        try {
          this.options.afterTurn?.(scope, input, engine.id);
        } catch (err) {
          logger.warn({ err: errorMessage(err) }, '对话后处理失败');
        }
        const titleFor = this.options.titleFor;
        if (firstTurn && titleFor && !conversation.title) {
          void titleFor(scope, input, reply)
            .then((t) => t && store.conversations.rename(scope, conversation.id, t))
            .catch((err: unknown) => logger.debug({ err: errorMessage(err) }, '生成会话标题失败'));
        }
      }
    }
  }
}
