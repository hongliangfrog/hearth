import { randomUUID } from 'node:crypto';
import type { Logger } from '@hearth/core';
import { errorMessage } from '@hearth/core';
import { parseSse } from '../sse.js';
import type {
  AgentEngine,
  EngineCapabilities,
  EngineEvent,
  EngineTurn,
  ProvisioningCheck,
  ProvisioningReport,
} from '../types.js';

/*
 * OpenDots 引擎适配器（docs/ENGINE_INTEGRATION.md「OpenDots 作为可选引擎」）。
 *
 * OpenDots 是 CopilotKit 的开源智能体工作台，对外暴露 CopilotKit runtime（AG-UI 协议）。
 * Hearth 作为客户端，跨进程无头驱动一个 Dot 跑一轮：
 *   POST {runtime}/agent/{dot}/run   body=RunAgentInput  → SSE 流式回 AG-UI 事件
 *   POST {runtime}/agent/{dot}/stop/{threadId}           → 取消本轮
 *   GET  {runtime}/info                                   → 健康：agents 里有没有这个 Dot
 *
 * 智能体循环、工具调用由 OpenDots 侧完成；家庭工具由 OpenDots 的 MCP 连接回连 Hearth MCP
 * 获得（工具名形如 mcp__hearth__matter_create），模型指向 Hearth 模型网关。这里只做「翻译」：
 * 把 AG-UI 事件翻成 Hearth 的 7 种 EngineEvent。会话续接靠 OpenDots 的 thread（持久化在其
 * Intelligence 存储里），Hearth 把 threadId 记在 engine_session 表；thread 丢了就换一个新 key
 * 带历史重建（对齐 dsh 适配器的 D1 逻辑）。
 *
 * 不 import @ag-ui/core（避免给 Hearth 引入 OpenDots 生态依赖）：AG-UI 的 EventType 枚举值
 * 等于其名字本身（稳定），这里按字符串常量防御式解析，未知事件一律忽略。
 */

export interface OpenDotsEngineOptions {
  id: string;
  /** OpenDots 服务根地址，例如 http://127.0.0.1:8710（不含 runtime 路径） */
  baseUrl: string;
  /** CopilotKit runtime 挂载路径，默认 /api/copilotkit */
  runtimePath: string;
  /** 充当这个大脑的 Dot / agent id */
  dot: string;
  apiKey?: string;
  timeoutMs: number;
  /** 续接不可用时，随请求携带的历史消息条数上限 */
  maxHistoryMessages: number;
  logger: Logger;
  /** verifyProvisioning 的提示用 */
  hearthModelGatewayUrl: string;
  hearthMcpUrl: string;
  /** OpenDots 报「thread 不存在」时上报（对齐 dsh）：清掉会话映射，下一轮带历史重建 */
  onSessionLost?: (conversationId: string) => void;
  /** 会话重建：换了一个新 threadId，按 (conversationId, newThreadId) 上报，回写 engine_session */
  onSessionRebuilt?: (conversationId: string, newThreadId: string) => void;
}

/** AG-UI 事件（只声明本适配器用到的字段）。 */
interface AgUiEvent {
  type?: string;
  delta?: string;
  messageId?: string;
  toolCallId?: string;
  toolCallName?: string;
  message?: string;
  code?: string;
  // 少数实现在 RUN_FINISHED 上带 usage；拿不到就留空，Hearth 记账为 0
  usage?: {
    inputTokens?: number;
    outputTokens?: number;
    promptTokens?: number;
    completionTokens?: number;
  };
}

/** AG-UI 消息（RunAgentInput.messages 的元素）。 */
interface AgUiMessage {
  id: string;
  role: 'system' | 'user' | 'assistant';
  content: string;
}

/** 判断一条错误是否表示「OpenDots 侧这个 thread 已经不在了」，据此触发重建。 */
function isThreadGone(text: string): boolean {
  return (
    /thread|session|conversation/i.test(text) &&
    /not\s*found|no\s*such|unknown|does\s*not\s*exist|missing|404/i.test(text)
  );
}

/** 把 Hearth 注入的上下文（相关记忆等）折进本轮用户消息，情境快照每轮都带（对齐 dsh）。 */
function foldContext(context: string | undefined, input: string): string {
  const c = context?.trim();
  return c ? `${c}\n\n---\n${input}` : input;
}

export class OpenDotsEngine implements AgentEngine {
  readonly id: string;
  /** 同一 Hearth 会话同时只跑一轮：OpenDots 的 thread 不接受并发写入 */
  private readonly sessionLocks = new Map<string, Promise<void>>();

  constructor(private readonly options: OpenDotsEngineOptions) {
    this.id = options.id;
  }

  capabilities(): EngineCapabilities {
    return {
      streaming: true,
      toolEvents: true,
      cancel: true,
      // 后台任务、记忆、技能统一由 Hearth 拥有（OpenDots 侧对应能力须关闭，见接入文档）
      backgroundTasks: false,
      nativeMemory: false,
      nativeSkills: false,
      multimodalInput: false,
      // OpenDots 把会话存在 thread（Intelligence）里，续接成立
      sessionResume: true,
    };
  }

  private get runtimeUrl(): string {
    const base = this.options.baseUrl.replace(/\/+$/, '');
    const path = this.options.runtimePath.startsWith('/')
      ? this.options.runtimePath
      : `/${this.options.runtimePath}`;
    return `${base}${path.replace(/\/+$/, '')}`;
  }

  private headers(): Record<string, string> {
    const h: Record<string, string> = {
      'content-type': 'application/json',
      accept: 'text/event-stream',
    };
    if (this.options.apiKey) h['authorization'] = `Bearer ${this.options.apiKey}`;
    return h;
  }

  async health(): Promise<{ ok: boolean; detail?: string }> {
    try {
      const res = await fetch(`${this.runtimeUrl}/info`, {
        headers: this.headers(),
        signal: AbortSignal.timeout(5000),
      });
      if (!res.ok) {
        await res.body?.cancel();
        return { ok: false, detail: `HTTP ${res.status}` };
      }
      const info = (await res.json().catch(() => undefined)) as
        | { agents?: Record<string, unknown> }
        | undefined;
      if (info?.agents && !Object.hasOwn(info.agents, this.options.dot)) {
        return { ok: false, detail: `Dot「${this.options.dot}」不在 runtime 的 agents 里` };
      }
      return { ok: true };
    } catch (err) {
      return { ok: false, detail: errorMessage(err) };
    }
  }

  async verifyProvisioning(): Promise<ProvisioningReport> {
    const checks: ProvisioningCheck[] = [];
    const health = await this.health();
    checks.push({
      id: 'reachable',
      ok: health.ok,
      detail: health.ok
        ? `OpenDots runtime 可访问：${this.runtimeUrl}`
        : `OpenDots runtime 不可访问：${health.detail ?? ''}`,
    });
    checks.push({
      id: 'engine_api_auth',
      ok: Boolean(this.options.apiKey),
      detail: this.options.apiKey
        ? '已配置 OpenDots 服务访问令牌'
        : '未配置访问令牌：本机其他程序可能直接调用 OpenDots，请开启其鉴权并设置 apiKeyRef',
    });
    // 以下项无法从外部自动确认，需按 docs/ENGINE_INTEGRATION.md 核对 OpenDots 部署
    checks.push({
      id: 'model_via_gateway',
      ok: null,
      detail: `请确认 OpenDots 的模型提供方指向 Hearth 模型网关：${this.options.hearthModelGatewayUrl}（OPENAI_BASE_URL）`,
    });
    checks.push({
      id: 'mcp_via_hearth',
      ok: null,
      detail: `请确认充当大脑的 Dot「${this.options.dot}」只连了 Hearth MCP：${this.options.hearthMcpUrl}（带引擎令牌），且这是它唯一的工具来源`,
    });
    checks.push({
      id: 'builtin_tools_disabled',
      ok: null,
      detail:
        '请确认 OpenDots 自带的浏览器 / Dot 电脑（OpenBot）/ shell / 文件 / Pages 工具在该 Dot 上全部关闭',
    });
    checks.push({
      id: 'web_search_disabled',
      ok: null,
      detail:
        '请确认公网检索已关闭：WEB_SEARCH_PROVIDER=disabled（否则查询与 URL 会发给 Parallel）',
    });
    checks.push({
      id: 'intelligence_local',
      ok: null,
      detail:
        '请确认 CopilotKit Intelligence 为本地自托管 / 本地 Docker，家庭对话不出本机（拒绝公网隧道）',
    });
    checks.push({
      id: 'telemetry_off',
      ok: null,
      detail: '请确认已关闭遥测：COPILOTKIT_TELEMETRY_DISABLED=true 或 DO_NOT_TRACK=1',
    });
    checks.push({
      id: 'egress_blocked',
      ok: null,
      detail: '请确认 OpenDots 进程无法直连外网（只能访问 Hearth），见 deploy/ 中的网络隔离配置',
    });
    return { engineId: this.id, ok: checks.every((c) => c.ok !== false), checks };
  }

  async *send(turn: EngineTurn, signal: AbortSignal): AsyncGenerator<EngineEvent> {
    const conversationId = turn.conversationId;
    // 按 Hearth 会话串行；threadId 可能因重建而变，不能拿它当锁键（对齐 dsh）
    const previous = this.sessionLocks.get(conversationId) ?? Promise.resolve();
    let release!: () => void;
    const current = new Promise<void>((r) => (release = r));
    this.sessionLocks.set(
      conversationId,
      previous.then(() => current),
    );
    await previous.catch(() => undefined);

    // 取消：主 signal 触发时，尽力通知 OpenDots 停掉这一 thread 的运行（fire-and-forget）
    const threadIdForCancel = turn.engineSessionId || conversationId;
    const onAbort = () => void this.stopThread(threadIdForCancel);
    signal.addEventListener('abort', onAbort, { once: true });

    try {
      let threadId = turn.engineSessionId || conversationId;
      let resumed = turn.resumed === true;
      // 最多两次尝试：首次失败若判定为 thread 丢失，换新 key 带历史重建再来一轮
      for (let attempt = 0; attempt < 2; attempt += 1) {
        const lastAttempt = attempt === 1;
        const outcome = yield* this.runOnce(turn, threadId, resumed, signal, lastAttempt);
        if (outcome === 'ok' || outcome === 'aborted' || outcome === 'error') return;
        // outcome === 'thread_gone'：首轮静默重建（对上层透明，对齐 dsh），二次仍丢失则已 yield error
        if (lastAttempt) return;
        const newThread = `${conversationId}#${randomUUID().slice(0, 8)}`;
        this.options.logger.warn(
          { engine: this.id, conversationId, from: threadId, to: newThread },
          'OpenDots 续接不可用，换新 threadId 带历史重建',
        );
        this.options.onSessionLost?.(conversationId);
        this.options.onSessionRebuilt?.(conversationId, newThread);
        threadId = newThread;
        resumed = false; // 新 thread：把 Hearth 存的历史带过去
      }
    } finally {
      signal.removeEventListener('abort', onAbort);
      release();
      if (this.sessionLocks.get(conversationId) === current)
        this.sessionLocks.delete(conversationId);
    }
  }

  /**
   * 向 OpenDots 发一轮 run 并把 AG-UI 事件翻成 EngineEvent。
   * 返回值告诉上层要不要重建：ok=正常收尾，aborted=被取消，thread_gone=需换 key 重试，error=已 yield 错误。
   * lastAttempt 为 false 时，thread 丢失只返回标记、不吐错误事件（让上层静默重建，对手机透明）。
   */
  private async *runOnce(
    turn: EngineTurn,
    threadId: string,
    resumed: boolean,
    signal: AbortSignal,
    lastAttempt: boolean,
  ): AsyncGenerator<EngineEvent, 'ok' | 'aborted' | 'thread_gone' | 'error'> {
    const body = {
      threadId,
      runId: randomUUID(),
      tools: [],
      context: [],
      state: {},
      forwardedProps: {},
      messages: this.buildMessages(turn, resumed),
    };

    let res: Response;
    try {
      res = await fetch(`${this.runtimeUrl}/agent/${encodeURIComponent(this.options.dot)}/run`, {
        method: 'POST',
        headers: this.headers(),
        body: JSON.stringify(body),
        signal: AbortSignal.any([signal, AbortSignal.timeout(this.options.timeoutMs)]),
      });
    } catch (err) {
      if (signal.aborted) return 'aborted';
      const msg = errorMessage(err);
      if (isThreadGone(msg)) {
        if (lastAttempt)
          yield {
            type: 'error',
            code: 'engine_session_gone',
            message: `OpenDots 会话丢失：${msg}`,
            retryable: true,
          };
        return 'thread_gone';
      }
      yield {
        type: 'error',
        code: 'engine_unreachable',
        message: `无法连接 OpenDots ${this.id}：${msg}`,
        retryable: true,
      };
      return 'error';
    }

    if (!res.ok || !res.body) {
      const text = await res.text().catch(() => '');
      await res.body?.cancel().catch(() => undefined);
      if (res.status === 404 || isThreadGone(text)) {
        if (lastAttempt)
          yield {
            type: 'error',
            code: 'engine_session_gone',
            message: `OpenDots 会话不存在（HTTP ${res.status}）${text ? `：${text.slice(0, 200)}` : ''}`,
            retryable: true,
          };
        return 'thread_gone';
      }
      yield {
        type: 'error',
        code: 'engine_http_error',
        message: `OpenDots ${this.id} 返回 HTTP ${res.status}${text ? `：${text.slice(0, 300)}` : ''}`,
        retryable: res.status >= 500 || res.status === 429,
      };
      return 'error';
    }

    let usage: { inputTokens?: number; outputTokens?: number } | undefined;
    let sawRunError: AgUiEvent | undefined;
    try {
      for await (const msg of parseSse(res.body, signal)) {
        if (signal.aborted) return 'aborted';
        let ev: AgUiEvent;
        try {
          ev = JSON.parse(msg.data) as AgUiEvent;
        } catch {
          continue; // 非 JSON 心跳/注释行
        }
        switch (ev.type) {
          case 'TEXT_MESSAGE_CONTENT':
            if (ev.delta) yield { type: 'text', delta: ev.delta };
            break;
          case 'TOOL_CALL_START':
            if (ev.toolCallId && ev.toolCallName) {
              yield { type: 'tool_call', id: ev.toolCallId, name: ev.toolCallName };
            }
            break;
          case 'TOOL_CALL_END':
            if (ev.toolCallId) yield { type: 'tool_result', id: ev.toolCallId, ok: true };
            break;
          case 'RUN_ERROR':
            sawRunError = ev;
            break;
          case 'RUN_FINISHED':
            usage = this.mapUsage(ev.usage);
            break;
          default:
            break; // 其余 AG-UI 事件（STATE_*、STEP_*、MESSAGES_SNAPSHOT…）本适配器不消费
        }
        if (sawRunError) break;
      }
    } catch (err) {
      if (signal.aborted) return 'aborted';
      this.options.logger.warn({ engine: this.id, err: errorMessage(err) }, 'OpenDots 流中断');
      yield {
        type: 'error',
        code: 'engine_stream_error',
        message: 'OpenDots 输出中断',
        retryable: true,
      };
      return 'error';
    } finally {
      await res.body?.cancel().catch(() => undefined);
    }

    // 取消会让 parseSse 的 reader.cancel() 正常结束循环（不抛错），这里补判定：
    // 被取消的一轮不产 done，交给上层按 cancelled 记账。
    if (signal.aborted) return 'aborted';

    if (sawRunError) {
      const text = sawRunError.message ?? 'OpenDots 返回错误';
      if (isThreadGone(text)) {
        if (lastAttempt)
          yield { type: 'error', code: 'engine_session_gone', message: text, retryable: true };
        return 'thread_gone';
      }
      yield {
        type: 'error',
        code: sawRunError.code ?? 'engine_error',
        message: text,
        retryable: true,
      };
      return 'error';
    }
    yield { type: 'done', usage };
    return 'ok';
  }

  /**
   * 组装 RunAgentInput.messages。
   * 续接（resumed）时只发本轮用户消息（OpenDots 的 thread 自带历史）；
   * 非续接（首轮 / 重建）时把 Hearth 存的历史一并带上，帮 OpenDots 冷启动。
   */
  private buildMessages(turn: EngineTurn, resumed: boolean): AgUiMessage[] {
    const user: AgUiMessage = {
      id: randomUUID(),
      role: 'user',
      content: foldContext(turn.context, turn.input),
    };
    if (resumed) return [user];
    const hist = turn.history.slice(-this.options.maxHistoryMessages);
    const messages: AgUiMessage[] = hist.map((m) => ({
      id: randomUUID(),
      role: m.role,
      content: m.content,
    }));
    messages.push(user);
    return messages;
  }

  private mapUsage(
    usage: AgUiEvent['usage'],
  ): { inputTokens?: number; outputTokens?: number } | undefined {
    if (!usage) return undefined;
    return {
      inputTokens: usage.inputTokens ?? usage.promptTokens,
      outputTokens: usage.outputTokens ?? usage.completionTokens,
    };
  }

  /** 通知 OpenDots 停止该 thread 的运行；失败静默（尽力而为）。 */
  private async stopThread(threadId: string): Promise<void> {
    try {
      const res = await fetch(
        `${this.runtimeUrl}/agent/${encodeURIComponent(this.options.dot)}/stop/${encodeURIComponent(threadId)}`,
        { method: 'POST', headers: this.headers(), signal: AbortSignal.timeout(5000) },
      );
      await res.body?.cancel().catch(() => undefined);
    } catch (err) {
      this.options.logger.debug(
        { engine: this.id, err: errorMessage(err) },
        '取消 OpenDots 运行失败（忽略）',
      );
    }
  }
}
