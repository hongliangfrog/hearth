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

export interface OpenAiCompatibleEngineOptions {
  id: string;
  /** 引擎的 OpenAI 兼容接口地址，例如 Hermes API Server：http://127.0.0.1:8642/v1 */
  baseUrl: string;
  apiKey?: string;
  model: string;
  timeoutMs: number;
  /** Hearth 模型网关的地址（用于 verifyProvisioning 的提示信息） */
  hearthModelGatewayUrl: string;
  hearthMcpUrl: string;
  logger: Logger;
}

interface ChatChunk {
  choices?: Array<{
    delta?: {
      content?: string | null;
      tool_calls?: Array<{
        index?: number;
        id?: string;
        function?: { name?: string; arguments?: string };
      }>;
    };
    finish_reason?: string | null;
  }>;
  usage?: { prompt_tokens?: number; completion_tokens?: number } | null;
  error?: { message?: string; code?: string };
}

/** Hermes `hermes.tool.progress` 事件 → EngineEvent。 */
function parseToolProgress(data: string): EngineEvent | undefined {
  try {
    const p = JSON.parse(data) as {
      tool?: string;
      toolCallId?: string;
      status?: string;
      label?: string;
    };
    if (!p.tool || !p.toolCallId) return undefined;
    if (p.status === 'running') return { type: 'tool_call', id: p.toolCallId, name: p.tool };
    if (p.status === 'completed') return { type: 'tool_result', id: p.toolCallId, ok: true };
    return undefined;
  } catch {
    return undefined;
  }
}

const SYSTEM_PREAMBLE =
  '你是这个家庭的事务管家，通过 Hearth 工具管理记忆和提醒。' +
  '涉及个人或家庭情况时先检索记忆；需要按时处理的事情建提醒；需要确认的操作如实告诉用户。回答简洁，使用中文。';

/**
 * 通用适配器：驱动任何暴露 OpenAI Chat Completions 接口的智能体引擎。
 *
 * Hermes Agent 的 API Server 提供 OpenAI 兼容接口，因此 Hermes 使用本适配器（engines.providers.hermes.kind = openai_compatible）。
 * 引擎内部自己完成工具调用循环（调用 Hearth MCP），这里只接收最终的流式文本。
 * 如果引擎在流中暴露了工具调用信息，会转换为 tool_call 事件，便于前端展示进度。
 */
export class OpenAiCompatibleEngine implements AgentEngine {
  readonly id: string;

  constructor(private readonly options: OpenAiCompatibleEngineOptions) {
    this.id = options.id;
  }

  capabilities(): EngineCapabilities {
    return {
      streaming: true,
      toolEvents: true,
      cancel: true,
      backgroundTasks: false,
      nativeMemory: true,
      nativeSkills: true,
      multimodalInput: false,
      // Hermes 一类兼容接口的会话在对方那边，但无法确认它存了多久；不续接，照旧每轮带历史
      sessionResume: false,
    };
  }

  private headers(): Record<string, string> {
    const h: Record<string, string> = { 'content-type': 'application/json' };
    if (this.options.apiKey) h['authorization'] = `Bearer ${this.options.apiKey}`;
    return h;
  }

  private url(path: string): string {
    return `${this.options.baseUrl.replace(/\/+$/, '')}/${path}`;
  }

  async health(): Promise<{ ok: boolean; detail?: string }> {
    try {
      const res = await fetch(this.url('models'), {
        headers: this.headers(),
        signal: AbortSignal.timeout(5000),
      });
      await res.body?.cancel();
      return res.ok ? { ok: true } : { ok: false, detail: `HTTP ${res.status}` };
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
        ? `引擎接口可访问：${this.options.baseUrl}`
        : `引擎接口不可访问：${health.detail ?? ''}`,
    });
    checks.push({
      id: 'engine_api_auth',
      ok: Boolean(this.options.apiKey),
      detail: this.options.apiKey
        ? '已配置引擎接口访问密钥'
        : '未配置引擎接口访问密钥：本机其他程序可能直接调用引擎，请在引擎侧开启鉴权并设置 apiKeyRef',
    });
    // 以下项无法从外部自动确认，需要按接入文档核对引擎配置
    checks.push({
      id: 'model_via_gateway',
      ok: null,
      detail: `请确认引擎的所有模型（主模型及摘要、视觉等辅助模型）都指向 Hearth 模型网关：${this.options.hearthModelGatewayUrl}`,
    });
    checks.push({
      id: 'mcp_via_hearth',
      ok: null,
      detail: `请确认引擎的 MCP 配置包含 Hearth：${this.options.hearthMcpUrl}`,
    });
    checks.push({
      id: 'builtin_tools_disabled',
      ok: null,
      detail: '请确认引擎自带的终端、文件、浏览器等高风险工具已关闭',
    });
    checks.push({
      id: 'egress_blocked',
      ok: null,
      detail: '请确认引擎进程无法直接访问外网（只能访问 Hearth），见 deploy/ 中的网络隔离配置',
    });
    return { engineId: this.id, ok: checks.every((c) => c.ok !== false), checks };
  }

  async *send(turn: EngineTurn, signal: AbortSignal): AsyncGenerator<EngineEvent> {
    const system = turn.context ? `${SYSTEM_PREAMBLE}\n\n${turn.context}` : SYSTEM_PREAMBLE;
    const messages = [
      { role: 'system', content: system },
      ...turn.history.map((m) => ({ role: m.role, content: m.content })),
      { role: 'user', content: turn.input },
    ];

    let res: Response;
    try {
      res = await fetch(this.url('chat/completions'), {
        method: 'POST',
        headers: {
          ...this.headers(),
          // Hermes：按成员划分其长期记忆的范围（需要开启 API_SERVER_KEY）。其他引擎会忽略未知请求头
          ...(this.options.apiKey ? { 'X-Hermes-Session-Key': `hearth:${turn.memberId}` } : {}),
        },
        body: JSON.stringify({
          model: this.options.model,
          messages,
          stream: true,
          stream_options: { include_usage: true },
        }),
        signal: AbortSignal.any([signal, AbortSignal.timeout(this.options.timeoutMs)]),
      });
    } catch (err) {
      if (signal.aborted) return;
      yield {
        type: 'error',
        code: 'engine_unreachable',
        message: `无法连接引擎 ${this.id}：${errorMessage(err)}`,
        retryable: true,
      };
      return;
    }

    if (!res.ok || !res.body) {
      const text = await res.text().catch(() => '');
      yield {
        type: 'error',
        code: 'engine_http_error',
        message: `引擎 ${this.id} 返回 HTTP ${res.status}${text ? `：${text.slice(0, 300)}` : ''}`,
        retryable: res.status >= 500 || res.status === 429,
      };
      return;
    }

    const toolNames = new Map<number, string>();
    let usage: { inputTokens?: number; outputTokens?: number } | undefined;
    try {
      for await (const msg of parseSse(res.body, signal)) {
        if (msg.data === '[DONE]') break;
        // Hermes 自定义事件：工具调用进度
        if (msg.event === 'hermes.tool.progress') {
          const progress = parseToolProgress(msg.data);
          if (progress) yield progress;
          continue;
        }
        if (msg.event !== undefined && msg.event !== 'message') continue;
        let chunk: ChatChunk;
        try {
          chunk = JSON.parse(msg.data) as ChatChunk;
        } catch {
          continue;
        }
        if (chunk.error) {
          yield {
            type: 'error',
            code: chunk.error.code ?? 'engine_error',
            message: chunk.error.message ?? '引擎返回错误',
            retryable: false,
          };
          return;
        }
        if (chunk.usage)
          usage = {
            inputTokens: chunk.usage.prompt_tokens,
            outputTokens: chunk.usage.completion_tokens,
          };
        for (const choice of chunk.choices ?? []) {
          const delta = choice.delta;
          if (!delta) continue;
          if (delta.content) yield { type: 'text', delta: delta.content };
          for (const tc of delta.tool_calls ?? []) {
            const index = tc.index ?? 0;
            const name = tc.function?.name;
            if (name && !toolNames.has(index)) {
              toolNames.set(index, name);
              yield { type: 'tool_call', id: tc.id ?? `${index}`, name };
            }
          }
        }
      }
    } catch (err) {
      if (signal.aborted) return;
      this.options.logger.warn({ engine: this.id, err: errorMessage(err) }, '引擎流中断');
      yield {
        type: 'error',
        code: 'engine_stream_error',
        message: '引擎输出中断',
        retryable: true,
      };
      return;
    }
    yield { type: 'done', usage };
  }
}
