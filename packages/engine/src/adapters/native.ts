import type { Logger, Origin } from '@hearth/core';
import { errorMessage, PRESENTATION_RULES } from '@hearth/core';
import { parseSse } from '../sse.js';
import type {
  ActionCard,
  AgentEngine,
  EngineCapabilities,
  EngineEvent,
  EngineTurn,
  ProvisioningReport,
} from '../types.js';

/** OpenAI function 格式的工具定义。 */
export interface NativeToolSpec {
  type: 'function';
  function: { name: string; description: string; parameters: Record<string, unknown> };
}

export interface NativeToolOutcome {
  ok: boolean;
  /** 返回给模型的文本 */
  text: string;
  /** 给界面展示的动作卡片（V2）：建提醒、记住、建事务等 */
  card?: ActionCard;
}

export interface NativeEngineOptions {
  id: string;
  /** 使用的模型网关虚拟模型名（hearth-auto / hearth-think …） */
  alias: string;
  maxToolRounds: number;
  timeoutMs: number;
  logger: Logger;
  /** 调用 Hearth 模型网关（进程内，不经过 HTTP），返回 OpenAI 兼容的响应 */
  llm: (body: Record<string, unknown>, memberId: string, signal: AbortSignal) => Promise<Response>;
  /** 这位成员当前可用的工具（静态工具 + 已授权的手机能力） */
  tools: (memberId: string) => NativeToolSpec[];
  /** 执行工具（授权、确认、审计由 Hearth 的执行管线负责） */
  execute: (
    name: string,
    args: unknown,
    caller: {
      memberId: string;
      origin: Origin;
      conversationId: string;
      idempotencyKey: string;
      /** 同一轮共用（会话 + 轮次戳），执行管线据此限制单轮调用次数 */
      budgetKey: string;
    },
  ) => Promise<NativeToolOutcome>;
  /** 系统提示中的当前时间，例如 “2026-09-29 21:00 （周二）” */
  now: () => string;
  /** 额外的系统提示（管家人设） */
  persona?: string;
  /** 主人设定的名字与风格（运行时读取，改了立即生效） */
  personaSpec?: () => PersonaSpec | undefined;
  /** 回答完成后生成“接着问”建议（V2）；默认开启 */
  suggestions?: boolean;
  /** 生成建议用的模型别名（默认与主模型相同） */
  suggestAlias?: string;
}

interface ToolCallAcc {
  id: string;
  name: string;
  args: string;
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

type Msg =
  | { role: 'system' | 'user'; content: string }
  | {
      role: 'assistant';
      content: string | null;
      tool_calls?: Array<{
        id: string;
        type: 'function';
        function: { name: string; arguments: string };
      }>;
    }
  | { role: 'tool'; tool_call_id: string; content: string };

/** 单个工具结果交给模型的最大长度（字符），超出截断，避免撑爆上下文。 */
export const MAX_TOOL_RESULT = 6000;

/** 人设（docs/BENCHMARK_MUSE.md M2）：名字与说话风格。 */
export interface PersonaSpec {
  name: string;
  style: 'concise' | 'warm' | 'playful' | 'formal';
  extra?: string;
}

const STYLE_TEXT: Record<PersonaSpec['style'], string> = {
  concise: '简洁干练：先说结论，少寒暄。',
  warm: '温暖体贴：像家里人一样关心，语气柔和，但不啰嗦。',
  playful: '轻松幽默：可以偶尔开个小玩笑，但正事说清楚。',
  formal: '正式稳重：用词得体，条理分明。',
};

/** 按人设生成系统提示的开头和风格说明（替换默认名字）。导出供测试。 */
export function personaPrompt(base: string, p: PersonaSpec | undefined): string {
  if (!p) return base;
  const named = base.replace('“Hearth”', `“${p.name}”`);
  return `${named}\n\n你的说话风格：${STYLE_TEXT[p.style]}${p.extra ? `\n主人的额外要求：${p.extra}` : ''}`;
}

export const NATIVE_PERSONA = [
  '你是这个家庭的 AI 管家“Hearth”，替主人和家人打理个人与家庭事务：日程提醒、待办事务、记账与开支、家人信息、目标跟进。',
  '',
  '做事方式：',
  '1. 涉及家里的人、事、钱、日程时，先用工具查（记忆、事务、账目、日历、简报），不要凭空猜；',
  '2. 主人交代的事：有明确时间的建提醒；需要多步跟进的建事务并拆步骤；家人的稳定信息记到记忆；',
  '3. 时间一律换算成带时区的完整时间（ISO 8601），“明天”“下周一”按下面给出的当前时间计算；时间不明确时按常识取值并在回复里说明（例如“先按早上 9 点”）；',
  '4. 工具返回“需要确认”时，告诉主人已经提交、去“需要你处理”里确认，不要重复调用；',
  '5. 付款、签约、对外发消息只做准备，由主人自己完成；',
  '6. 发现和目标相关、或者主人可能没注意到的事（冲突、到期、异常支出），顺带提一句。',
  '',
  '说话方式：',
  '- 第一句话就是结论或做了什么，例如“好，明早 8 点提醒你交研学费。”；',
  '- 口语、简短，一般不超过 4 句；需要列举时用短列表，最多 5 条；',
  '- 金额写成 ¥380，时间写成“明天 8:00”“周五 18:30”；',
  '- 不说“作为 AI”“我无法”这类话；做不到就直接说原因和替代办法；',
  '- 不复述工具的原始输出，不暴露 ID。',
  '',
  PRESENTATION_RULES,
].join('\n');

const SUGGEST_PROMPT =
  '根据上面的对话，给主人 3 个接下来最可能想说的话（以主人的口吻，每条不超过 14 个字，具体、可直接执行，' +
  '例如“提前一天再提醒我”“这个月还剩多少预算”）。只输出 JSON 数组，例如 ["…","…","…"]，不要其他内容。';

/**
 * Hearth 内置引擎：在 Hearth 进程内完成“模型 → 工具 → 模型”循环。
 * 模型经 Hearth 模型网关（隐私路由、审计照常生效），工具经 Hearth 执行管线（授权、确认、审计照常生效）。
 * 不依赖外部智能体框架，适合以云端强模型（千问等）为主力的部署。
 */
export class NativeEngine implements AgentEngine {
  readonly id: string;

  constructor(private readonly options: NativeEngineOptions) {
    this.id = options.id;
  }

  capabilities(): EngineCapabilities {
    return {
      streaming: true,
      toolEvents: true,
      cancel: true,
      backgroundTasks: true,
      nativeMemory: false,
      nativeSkills: false,
      multimodalInput: false,
      // 内置引擎每轮都由 Hearth 重发历史，不存自己的会话（需求 2.3）
      sessionResume: false,
    };
  }

  async health(): Promise<{ ok: boolean; detail?: string }> {
    return { ok: true, detail: `内置引擎（模型 ${this.options.alias}）` };
  }

  async verifyProvisioning(): Promise<ProvisioningReport> {
    return {
      engineId: this.id,
      ok: true,
      checks: [
        { id: 'model_via_gateway', ok: true, detail: '模型调用在进程内经过 Hearth 模型网关' },
        { id: 'mcp_via_hearth', ok: true, detail: '工具在进程内经过 Hearth 执行管线' },
        { id: 'builtin_tools_disabled', ok: true, detail: '没有终端、文件、浏览器等高风险工具' },
      ],
    };
  }

  async *send(turn: EngineTurn, signal: AbortSignal): AsyncGenerator<EngineEvent> {
    const o = this.options;
    const timeout = AbortSignal.timeout(o.timeoutMs);
    const sig = AbortSignal.any([signal, timeout]);

    const system = [
      personaPrompt(o.persona ?? NATIVE_PERSONA, o.personaSpec?.()),
      '',
      `当前时间：${o.now()}`,
      turn.context ? `\n${turn.context}` : '',
    ].join('\n');
    const messages: Msg[] = [
      { role: 'system', content: system },
      ...turn.history.map((m) => ({ role: m.role, content: m.content }) as Msg),
      { role: 'user', content: turn.input },
    ];
    const tools = o.tools(turn.memberId);
    /** 本轮起点，参与幂等键：不同轮次即使模型复用了调用 ID 也不会互相覆盖 */
    const turnStamp = Date.now().toString(36);
    let inputTokens = 0;
    let outputTokens = 0;
    let answer = '';

    for (let round = 0; ; round++) {
      // 超过工具轮数上限：不再提供工具，要求模型直接回答
      const allowTools = round < o.maxToolRounds && tools.length > 0;
      const body = {
        model: o.alias,
        messages,
        stream: true,
        ...(allowTools ? { tools, tool_choice: 'auto' } : {}),
      };

      // V1：还没有输出任何内容时，可重试错误自动重试一次
      let attempt = 0;
      let content = '';
      let calls = new Map<number, ToolCallAcc>();
      for (;;) {
        const r = yield* this.streamOnce(body, turn.memberId, sig, signal, timeout);
        if (r.kind === 'aborted') return;
        if (r.kind === 'ok') {
          content = r.content;
          calls = r.calls;
          inputTokens += r.inputTokens;
          outputTokens += r.outputTokens;
          break;
        }
        // r.kind === 'error'
        if (r.error.retryable && !r.emitted && attempt === 0 && !timeout.aborted) {
          attempt++;
          o.logger.warn({ engine: this.id, code: r.error.code }, '模型调用失败，重试一次');
          await sleep(800, sig);
          if (signal.aborted) return;
          continue;
        }
        yield r.error;
        return;
      }
      answer += content;

      const toolCalls = [...calls.values()].filter((c) => c.name);
      if (toolCalls.length === 0) {
        if (o.suggestions !== false && answer.trim()) {
          const suggestions = await this.suggest(messages, answer, turn.memberId, signal);
          if (suggestions.length > 0) yield { type: 'suggestions', items: suggestions };
        }
        yield { type: 'done', usage: { inputTokens, outputTokens } };
        return;
      }

      toolCalls.forEach((c, i) => {
        if (!c.id) c.id = `call_${round}_${i}`;
      });
      messages.push({
        role: 'assistant',
        content: content || null,
        tool_calls: toolCalls.map((c) => ({
          id: c.id,
          type: 'function',
          function: { name: c.name, arguments: c.args || '{}' },
        })),
      });
      // 工具之间通常有先后依赖（先查再改），按顺序执行
      for (const c of toolCalls) {
        let args: unknown = {};
        let outcome: NativeToolOutcome;
        try {
          args = c.args.trim() === '' ? {} : JSON.parse(c.args);
        } catch {
          args = undefined;
        }
        yield { type: 'tool_call', id: c.id, name: c.name, args };
        if (args === undefined) {
          outcome = { ok: false, text: '参数不是合法的 JSON，请修正后重试' };
        } else {
          try {
            outcome = await o.execute(c.name, args, {
              memberId: turn.memberId,
              origin: turn.origin,
              conversationId: turn.conversationId,
              // 幂等键：会话 + 本轮起点 + 第几轮推理 + 模型给的调用 ID。
              // 同一轮里网络重试、模型重放同一个调用不会重复执行
              idempotencyKey: `${turn.conversationId}:${turnStamp}:${round}:${c.id}`,
              budgetKey: `${turn.conversationId}:${turnStamp}`,
            });
          } catch (err) {
            outcome = { ok: false, text: `工具执行失败：${errorMessage(err)}` };
          }
        }
        yield {
          type: 'tool_result',
          id: c.id,
          ok: outcome.ok,
          summary: outcome.text.slice(0, 200),
          ...(outcome.card ? { card: outcome.card } : {}),
        };
        messages.push({ role: 'tool', tool_call_id: c.id, content: truncate(outcome.text) });
        if (signal.aborted) return;
      }
      // 如果模型在调用工具前说过话，和下一轮的回答之间换行
      if (content) {
        yield { type: 'text', delta: '\n\n' };
        answer += '\n\n';
      }
    }
  }

  /** 一次流式调用：边收边转发文字，返回完整结果或错误。 */
  private async *streamOnce(
    body: Record<string, unknown>,
    memberId: string,
    sig: AbortSignal,
    signal: AbortSignal,
    timeout: AbortSignal,
  ): AsyncGenerator<
    EngineEvent,
    | {
        kind: 'ok';
        content: string;
        calls: Map<number, ToolCallAcc>;
        inputTokens: number;
        outputTokens: number;
      }
    | { kind: 'error'; error: Extract<EngineEvent, { type: 'error' }>; emitted: boolean }
    | { kind: 'aborted' }
  > {
    const o = this.options;
    let res: Response;
    try {
      res = await o.llm(body, memberId, sig);
    } catch (err) {
      if (signal.aborted) return { kind: 'aborted' };
      return {
        kind: 'error',
        emitted: false,
        error: {
          type: 'error',
          code: timeout.aborted ? 'engine_timeout' : 'model_unavailable',
          message: timeout.aborted ? '管家想得太久了，请稍后再试' : friendly(errorMessage(err)),
          retryable: true,
        },
      };
    }
    if (!res.ok || !res.body) {
      const text = await res.text().catch(() => '');
      o.logger.warn(
        { engine: this.id, status: res.status, body: text.slice(0, 300) },
        '模型返回错误',
      );
      return {
        kind: 'error',
        emitted: false,
        error: {
          type: 'error',
          code: 'model_http_error',
          message: httpMessage(res.status),
          retryable: res.status >= 500 || res.status === 429,
        },
      };
    }

    let content = '';
    let inputTokens = 0;
    let outputTokens = 0;
    const calls = new Map<number, ToolCallAcc>();
    try {
      for await (const msg of parseSse(res.body, sig)) {
        if (msg.data === '[DONE]') break;
        let chunk: ChatChunk;
        try {
          chunk = JSON.parse(msg.data) as ChatChunk;
        } catch {
          continue;
        }
        if (chunk.error) {
          return {
            kind: 'error',
            emitted: content.length > 0,
            error: {
              type: 'error',
              code: chunk.error.code ?? 'model_error',
              message: chunk.error.message ?? '模型返回错误',
              retryable: false,
            },
          };
        }
        if (chunk.usage) {
          inputTokens += chunk.usage.prompt_tokens ?? 0;
          outputTokens += chunk.usage.completion_tokens ?? 0;
        }
        for (const choice of chunk.choices ?? []) {
          const d = choice.delta;
          if (!d) continue;
          if (d.content) {
            content += d.content;
            yield { type: 'text', delta: d.content };
          }
          for (const tc of d.tool_calls ?? []) {
            const idx = tc.index ?? 0;
            const acc = calls.get(idx) ?? { id: '', name: '', args: '' };
            if (tc.id) acc.id = tc.id;
            if (tc.function?.name) acc.name += tc.function.name;
            if (tc.function?.arguments) acc.args += tc.function.arguments;
            calls.set(idx, acc);
          }
        }
      }
    } catch (err) {
      if (signal.aborted) return { kind: 'aborted' };
      o.logger.warn({ engine: this.id, err: errorMessage(err) }, '模型输出中断');
      return {
        kind: 'error',
        emitted: content.length > 0,
        error: {
          type: 'error',
          code: timeout.aborted ? 'engine_timeout' : 'model_stream_error',
          message: timeout.aborted ? '管家想得太久了，请稍后再试' : '回复中断了，请重试',
          retryable: true,
        },
      };
    }
    return { kind: 'ok', content, calls, inputTokens, outputTokens };
  }

  /** V2：生成“接着问”建议。任何失败都返回空数组，不影响主回复。 */
  private async suggest(
    messages: Msg[],
    answer: string,
    memberId: string,
    signal: AbortSignal,
  ): Promise<string[]> {
    const o = this.options;
    // 只带最近几轮文字对话，不带工具细节，节省 token
    const recent: Array<{ role: 'user'; content: string }> = [];
    for (const m of messages)
      if (m.role === 'user') recent.push({ role: 'user', content: m.content });
    recent.splice(0, Math.max(0, recent.length - 3));
    try {
      const res = await o.llm(
        {
          model: o.suggestAlias ?? o.alias,
          stream: false,
          temperature: 0.7,
          max_tokens: 120,
          messages: [
            { role: 'system', content: '你帮家庭管家 App 生成“接着问”建议。' },
            ...recent,
            { role: 'assistant', content: answer.slice(0, 1500) },
            { role: 'user', content: SUGGEST_PROMPT },
          ],
        },
        memberId,
        AbortSignal.any([signal, AbortSignal.timeout(8000)]),
      );
      if (!res.ok) return [];
      const json = (await res.json()) as { choices?: Array<{ message?: { content?: string } }> };
      return parseSuggestions(json.choices?.[0]?.message?.content ?? '');
    } catch {
      return [];
    }
  }
}

/** 解析模型给出的建议数组：容忍代码块包裹，去重、限长、最多 3 条。导出供测试。 */
export function parseSuggestions(raw: string): string[] {
  const start = raw.indexOf('[');
  const end = raw.lastIndexOf(']');
  if (start < 0 || end <= start) return [];
  try {
    const arr = JSON.parse(raw.slice(start, end + 1)) as unknown;
    if (!Array.isArray(arr)) return [];
    const out: string[] = [];
    for (const x of arr) {
      if (typeof x !== 'string') continue;
      const s = x.trim().replace(/^["“]|["”]$/g, '');
      if (s.length < 2 || s.length > 20 || out.includes(s)) continue;
      out.push(s);
      if (out.length === 3) break;
    }
    return out;
  } catch {
    return [];
  }
}

export function truncate(text: string, max = MAX_TOOL_RESULT): string {
  return text.length <= max
    ? text
    : `${text.slice(0, max)}\n……（结果过长，已截断。需要更多请缩小查询范围）`;
}

function httpMessage(status: number): string {
  if (status === 429) return '模型暂时太忙了，请稍后再试';
  if (status === 401 || status === 403) return '模型的访问密钥无效，请检查 API Key 配置';
  if (status === 402) return '模型账户余额不足';
  if (status === 503) return '现在没有可用的模型，请检查模型配置和网络';
  if (status >= 500) return '模型服务暂时出错了，请稍后再试';
  return `模型拒绝了这个请求（HTTP ${status}）`;
}

function friendly(message: string): string {
  if (/个人信息|家里或手机/.test(message)) return message;
  if (/fetch failed|ECONN|ENOTFOUND|network/i.test(message)) return '连不上模型服务，请检查网络';
  return message;
}

function sleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    const t = setTimeout(resolve, ms);
    signal.addEventListener(
      'abort',
      () => {
        clearTimeout(t);
        resolve();
      },
      { once: true },
    );
  });
}
