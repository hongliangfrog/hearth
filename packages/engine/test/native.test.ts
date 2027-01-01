import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { NativeEngine, parseSuggestions, truncate } from '../src/index.js';
import type { EngineEvent, EngineTurn, NativeEngineOptions } from '../src/index.js';

const logger = createLogger({ level: 'silent' });

/** 把若干 chunk 编成 OpenAI 流式 SSE 响应。 */
function sse(chunks: unknown[]): Response {
  const body = chunks.map((c) => `data: ${JSON.stringify(c)}\n\n`).join('') + 'data: [DONE]\n\n';
  return new Response(body, { status: 200, headers: { 'content-type': 'text/event-stream' } });
}

const text = (s: string) => ({ choices: [{ delta: { content: s } }] });
const call = (id: string, name: string, args: string, index = 0) => ({
  choices: [{ delta: { tool_calls: [{ index, id, function: { name, arguments: args } }] } }],
});

const turn: EngineTurn = {
  memberId: 'mbr_1',
  conversationId: 'cnv_1',
  origin: 'user',
  history: [],
  input: '明天 8 点提醒我交研学费',
};

function engine(
  responses: Response[],
  over: Partial<NativeEngineOptions> = {},
): { e: NativeEngine; bodies: Array<Record<string, unknown>>; executed: string[] } {
  const bodies: Array<Record<string, unknown>> = [];
  const executed: string[] = [];
  const e = new NativeEngine({
    id: 'butler',
    alias: 'hearth-auto',
    maxToolRounds: 3,
    timeoutMs: 5000,
    logger,
    // 默认关闭建议，避免多消耗一个预置响应；需要时在用例里打开
    suggestions: false,
    now: () => '2026-09-29 21:00 （周二）',
    llm: async (body) => {
      bodies.push(JSON.parse(JSON.stringify(body)) as Record<string, unknown>);
      const r = responses.shift();
      if (!r) throw new Error('no more responses');
      return r;
    },
    tools: () => [
      {
        type: 'function',
        function: {
          name: 'reminder_create',
          description: '建提醒',
          parameters: { type: 'object' },
        },
      },
    ],
    execute: async (name, args) => {
      executed.push(`${name}:${JSON.stringify(args)}`);
      return { ok: true, text: '已创建提醒' };
    },
    ...over,
  });
  return { e, bodies, executed };
}

async function collect(e: NativeEngine, signal = new AbortController().signal) {
  const out: EngineEvent[] = [];
  for await (const ev of e.send(turn, signal)) out.push(ev);
  return out;
}

describe('NativeEngine', () => {
  it('没有工具调用时直接输出文本', async () => {
    const { e } = engine([sse([text('你好'), text('，主人')])]);
    const events = await collect(e);
    expect(
      events.filter((x) => x.type === 'text').map((x) => (x as { delta: string }).delta),
    ).toEqual(['你好', '，主人']);
    expect(events.at(-1)?.type).toBe('done');
  });

  it('执行工具后把结果交回模型，再输出最终回答', async () => {
    const { e, bodies, executed } = engine([
      sse([call('c1', 'reminder_create', '{"title":"交研'), call('', '', '学费"}')]),
      sse([text('好的，明早 8 点提醒你')]),
    ]);
    const events = await collect(e);
    // 分片的参数被拼接完整
    expect(executed).toEqual(['reminder_create:{"title":"交研学费"}']);
    expect(events.map((x) => x.type)).toEqual(['tool_call', 'tool_result', 'text', 'done']);
    // 第二轮请求带上了 assistant.tool_calls 与 tool 结果
    const second = bodies[1]?.['messages'] as Array<Record<string, unknown>>;
    expect(second.at(-2)?.['role']).toBe('assistant');
    expect(second.at(-1)).toMatchObject({
      role: 'tool',
      tool_call_id: 'c1',
      content: '已创建提醒',
    });
    // 系统提示里带当前时间
    const system = (bodies[0]?.['messages'] as Array<{ content: string }>)[0]?.content ?? '';
    expect(system).toContain('2026-09-29 21:00');
  });

  it('参数不是合法 JSON 时不执行，把错误交回模型', async () => {
    const { e, executed, bodies } = engine([
      sse([call('c1', 'reminder_create', '{bad')]),
      sse([text('抱歉，我再试一次')]),
    ]);
    const events = await collect(e);
    expect(executed).toEqual([]);
    expect(events.find((x) => x.type === 'tool_result')).toMatchObject({ ok: false });
    const second = bodies[1]?.['messages'] as Array<Record<string, unknown>>;
    expect(String(second.at(-1)?.['content'])).toContain('JSON');
  });

  it('达到工具轮数上限后不再提供工具', async () => {
    const loop = () => sse([call('c', 'reminder_create', '{}')]);
    const { e, bodies } = engine([loop(), loop(), loop(), sse([text('做完了')])], {
      maxToolRounds: 3,
    });
    await collect(e);
    expect(bodies).toHaveLength(4);
    expect(bodies[2]?.['tools']).toBeDefined();
    expect(bodies[3]?.['tools']).toBeUndefined();
  });

  it('可重试错误自动重试一次；两次都失败才报错', async () => {
    const { e, bodies } = engine([
      new Response('busy', { status: 503 }),
      new Response('busy', { status: 503 }),
    ]);
    const events = await collect(e);
    expect(bodies).toHaveLength(2);
    expect(events).toEqual([
      expect.objectContaining({ type: 'error', code: 'model_http_error', retryable: true }),
    ]);
  });

  it('第一次 429、重试成功时正常回答', async () => {
    const { e } = engine([new Response('slow down', { status: 429 }), sse([text('好的')])]);
    const events = await collect(e);
    expect(events.map((x) => x.type)).toEqual(['text', 'done']);
  });

  it('回答完成后输出“接着问”建议', async () => {
    const suggest = new Response(
      JSON.stringify({
        choices: [{ message: { content: '["提前一天提醒","看看本月预算","好的"]' } }],
      }),
      { status: 200, headers: { 'content-type': 'application/json' } },
    );
    const { e } = engine([sse([text('好，明早 8 点提醒你')]), suggest], { suggestions: true });
    const events = await collect(e);
    expect(events.find((x) => x.type === 'suggestions')).toEqual({
      type: 'suggestions',
      items: ['提前一天提醒', '看看本月预算', '好的'],
    });
    expect(events.at(-1)?.type).toBe('done');
  });

  it('工具结果带卡片时透传给界面', async () => {
    const { e } = engine([sse([call('c1', 'reminder_create', '{}')]), sse([text('好')])], {
      execute: async () => ({
        ok: true,
        text: '已创建',
        card: { kind: 'reminder', title: '交研学费', undo: 'jnl_1' },
      }),
    });
    const events = await collect(e);
    expect(events.find((x) => x.type === 'tool_result')).toMatchObject({
      card: { kind: 'reminder', title: '交研学费', undo: 'jnl_1' },
    });
  });

  it('模型不可达时输出错误事件而不是抛异常', async () => {
    const { e } = engine([], {
      llm: async () => {
        throw new Error('ECONNREFUSED');
      },
    });
    const events = await collect(e);
    expect(events[0]).toMatchObject({ type: 'error', code: 'model_unavailable' });
  });
});

describe('parseSuggestions / truncate', () => {
  it('容忍代码块包裹，去重，最多 3 条，过长的丢弃', () => {
    expect(
      parseSuggestions(
        '```json\n["a1","a1","b2","这一条实在是太长了太长了超过二十个字的建议","c3","d4"]\n```',
      ),
    ).toEqual(['a1', 'b2', 'c3']);
    expect(parseSuggestions('没有数组')).toEqual([]);
    expect(parseSuggestions('[1,2,3]')).toEqual([]);
  });

  it('超长工具结果截断并提示', () => {
    const t = truncate('x'.repeat(100), 10);
    expect(t.startsWith('xxxxxxxxxx\n')).toBe(true);
    expect(t).toContain('已截断');
    expect(truncate('短', 10)).toBe('短');
  });
});
