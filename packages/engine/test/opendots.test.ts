import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { createLogger } from '@hearth/core';
import { OpenDotsEngine, type EngineEvent, type EngineTurn } from '../src/index.js';

const logger = createLogger({ level: 'silent' });

interface Captured {
  method: string;
  path: string;
  body?: Record<string, unknown>;
}

/**
 * 一个最小 OpenDots runtime 替身：按脚本对 /info、/agent/{dot}/run、/agent/{dot}/stop/{threadId}
 * 作出响应，并记录收到的请求。run 的响应是 AG-UI 事件的 SSE 流。
 */
class MockOpenDots {
  private server: Server | null = null;
  readonly requests: Captured[] = [];
  /** 每次 run 依次取出一个脚本：事件数组（正常流）或 {status, text}（HTTP 错误） */
  runScript: Array<AgUiEventLike[] | { status: number; text?: string }> = [];
  /** 若为真，run 会发出首个文本后挂住流不结束（用于测取消） */
  hangAfterFirstText = false;
  private closeStreams: Array<() => void> = [];

  async start(): Promise<string> {
    this.server = createServer((req, res) => void this.handle(req, res));
    await new Promise<void>((r) => this.server!.listen(0, '127.0.0.1', r));
    const port = (this.server!.address() as AddressInfo).port;
    return `http://127.0.0.1:${port}`;
  }

  async stop(): Promise<void> {
    for (const c of this.closeStreams) c();
    await new Promise<void>((r) => this.server?.close(() => r()));
    this.server = null;
  }

  private async handle(req: IncomingMessage, res: ServerResponse) {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    const chunks: Buffer[] = [];
    for await (const c of req) chunks.push(c as Buffer);
    const raw = Buffer.concat(chunks).toString('utf8');
    const body = raw ? (JSON.parse(raw) as Record<string, unknown>) : undefined;
    this.requests.push({ method: req.method ?? '', path: url.pathname, body });
    res.on('close', () => undefined);

    if (url.pathname.endsWith('/info') && req.method === 'GET') {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ mode: 'intelligence', agents: { butler: {} } }));
      return;
    }
    if (/\/agent\/[^/]+\/stop\//.test(url.pathname) && req.method === 'POST') {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end('{}');
      return;
    }
    if (/\/agent\/[^/]+\/run$/.test(url.pathname) && req.method === 'POST') {
      const step = this.runScript.shift();
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      if (!step || !Array.isArray(step)) {
        const err = step as { status: number; text?: string } | undefined;
        res.write(
          `data: ${JSON.stringify({ type: 'RUN_ERROR', message: err?.text ?? 'boom' })}\n\n`,
        );
        res.end();
        return;
      }
      let ended = false;
      const close = () => {
        if (!ended) {
          ended = true;
          res.end();
        }
      };
      this.closeStreams.push(close);
      for (const ev of step) {
        if (ended) return;
        res.write(`data: ${JSON.stringify(ev)}\n\n`);
        if (this.hangAfterFirstText && ev.type === 'TEXT_MESSAGE_CONTENT') {
          // 发完第一个文本就挂住，等客户端取消
          return;
        }
      }
      close();
      return;
    }
    res.writeHead(404, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ error: 'not found' }));
  }
}

type AgUiEventLike = Record<string, unknown> & { type: string };

const textEv = (delta: string): AgUiEventLike => ({ type: 'TEXT_MESSAGE_CONTENT', delta });
const toolStart = (id: string, name: string): AgUiEventLike => ({
  type: 'TOOL_CALL_START',
  toolCallId: id,
  toolCallName: name,
});
const toolEnd = (id: string): AgUiEventLike => ({ type: 'TOOL_CALL_END', toolCallId: id });
const runFinished: AgUiEventLike = { type: 'RUN_FINISHED' };

const baseTurn: EngineTurn = {
  memberId: 'mbr_1',
  conversationId: 'cnv_1',
  origin: 'user',
  history: [
    { role: 'user', content: ' earlier q' },
    { role: 'assistant', content: 'earlier a' },
  ],
  input: '明天 8 点提醒我交研学费',
  context: '相关记忆：孩子在读高三',
};

function engineAt(
  baseUrl: string,
  over: Partial<ConstructorParameters<typeof OpenDotsEngine>[0]> = {},
) {
  return new OpenDotsEngine({
    id: 'opendots',
    baseUrl,
    runtimePath: '/api/copilotkit',
    dot: 'butler',
    timeoutMs: 5000,
    maxHistoryMessages: 40,
    logger,
    hearthModelGatewayUrl: 'http://127.0.0.1:8700/llm/v1',
    hearthMcpUrl: 'http://127.0.0.1:8700/mcp',
    ...over,
  });
}

async function collect(iter: AsyncIterable<EngineEvent>): Promise<EngineEvent[]> {
  const out: EngineEvent[] = [];
  for await (const e of iter) out.push(e);
  return out;
}

describe('OpenDotsEngine', () => {
  let mock: MockOpenDots;
  let url: string;

  beforeAll(async () => {
    mock = new MockOpenDots();
    url = await mock.start();
  });
  afterEach(() => {
    mock.requests.length = 0;
    mock.runScript = [];
    mock.hangAfterFirstText = false;
  });
  afterAll(async () => {
    await mock.stop();
  });

  it('capabilities 声明流式/工具事件/取消/续接，且后台/记忆/技能归 Hearth', () => {
    const c = engineAt(url).capabilities();
    expect(c).toMatchObject({
      streaming: true,
      toolEvents: true,
      cancel: true,
      sessionResume: true,
      backgroundTasks: false,
      nativeMemory: false,
      nativeSkills: false,
    });
  });

  it('health：Dot 存在于 agents 时 ok', async () => {
    expect(await engineAt(url).health()).toEqual({ ok: true });
    expect((await engineAt(url, { dot: 'ghost' }).health()).ok).toBe(false);
  });

  it('首轮把 AG-UI 事件翻成 EngineEvent，并按 conversationId 建 thread、带上历史', async () => {
    mock.runScript = [
      [
        { type: 'RUN_STARTED' },
        textEv('好的'),
        textEv('，已记下'),
        toolStart('t1', 'mcp__hearth__reminder_create'),
        toolEnd('t1'),
        runFinished,
      ],
    ];
    const events = await collect(engineAt(url).send(baseTurn, new AbortController().signal));

    expect(events).toEqual([
      { type: 'text', delta: '好的' },
      { type: 'text', delta: '，已记下' },
      { type: 'tool_call', id: 't1', name: 'mcp__hearth__reminder_create' },
      { type: 'tool_result', id: 't1', ok: true },
      { type: 'done', usage: undefined },
    ]);

    const run = mock.requests.find((r) => r.path.endsWith('/run'));
    expect(run?.method).toBe('POST');
    expect(run?.path).toBe('/api/copilotkit/agent/butler/run');
    expect(run?.body?.threadId).toBe('cnv_1'); // 首轮无 engineSessionId → 用 conversationId
    const messages = run?.body?.messages as Array<{ role: string; content: string }>;
    expect(messages).toHaveLength(3); // 历史 2 + 本轮 1
    expect(messages[2].content).toContain('明天 8 点提醒我交研学费');
    expect(messages[2].content).toContain('相关记忆：孩子在读高三'); // 上下文折进本轮用户消息
  });

  it('续接时只发本轮用户消息，并复用持久化的 threadId', async () => {
    mock.runScript = [[textEv('嗯'), runFinished]];
    const turn: EngineTurn = { ...baseTurn, resumed: true, engineSessionId: 'cnv_1#abc' };
    await collect(engineAt(url).send(turn, new AbortController().signal));

    const run = mock.requests.find((r) => r.path.endsWith('/run'));
    expect(run?.body?.threadId).toBe('cnv_1#abc');
    const messages = run?.body?.messages as unknown[];
    expect(messages).toHaveLength(1); // 只发本轮
  });

  it('thread 丢失时对上层透明地换新 key 带历史重建', async () => {
    mock.runScript = [
      [{ type: 'RUN_ERROR', message: 'thread not found' }], // 首轮：会话没了
      [textEv('重建后好的'), runFinished], // 重建后成功
    ];
    const onSessionLost = vi.fn();
    const onSessionRebuilt = vi.fn();
    const events = await collect(
      engineAt(url, { onSessionLost, onSessionRebuilt }).send(
        baseTurn,
        new AbortController().signal,
      ),
    );

    // 不向手机吐错误，直接给重建后的正常结果
    expect(events).toEqual([
      { type: 'text', delta: '重建后好的' },
      { type: 'done', usage: undefined },
    ]);
    expect(onSessionLost).toHaveBeenCalledWith('cnv_1');
    expect(onSessionRebuilt).toHaveBeenCalledTimes(1);
    const newThread = onSessionRebuilt.mock.calls[0][1] as string;
    expect(newThread).not.toBe('cnv_1');

    const runs = mock.requests.filter((r) => r.path.endsWith('/run'));
    expect(runs).toHaveLength(2);
    expect(runs[1].body?.threadId).toBe(newThread);
    // 重建这一轮 resumed=false：把历史带过去
    expect(runs[1].body?.messages as unknown[]).toHaveLength(3);
  });

  it('二次仍 thread 丢失才吐可重试错误', async () => {
    mock.runScript = [
      [{ type: 'RUN_ERROR', message: 'thread not found' }],
      [{ type: 'RUN_ERROR', message: 'thread not found' }],
    ];
    const events = await collect(engineAt(url).send(baseTurn, new AbortController().signal));
    expect(events).toEqual([
      { type: 'error', code: 'engine_session_gone', message: 'thread not found', retryable: true },
    ]);
  });

  it('非会话类错误直接吐 engine_error', async () => {
    mock.runScript = [[{ type: 'RUN_ERROR', message: '模型超时', code: 'provider_timeout' }]];
    const events = await collect(engineAt(url).send(baseTurn, new AbortController().signal));
    expect(events).toEqual([
      { type: 'error', code: 'provider_timeout', message: '模型超时', retryable: true },
    ]);
  });

  it('取消：中断流并通知 OpenDots stop', async () => {
    mock.hangAfterFirstText = true;
    mock.runScript = [[textEv('前半'), runFinished]];
    const controller = new AbortController();
    const seen: EngineEvent[] = [];
    const done = (async () => {
      for await (const e of engineAt(url).send(baseTurn, controller.signal)) {
        seen.push(e);
        if (e.type === 'text') controller.abort(); // 收到第一个文本就取消
      }
    })();
    await done;

    expect(seen.some((e) => e.type === 'text')).toBe(true);
    expect(seen.some((e) => e.type === 'done')).toBe(false); // 被取消，不产 done
    // stop 通知是 fire-and-forget，轮询等待它到达
    await vi.waitFor(() => {
      expect(mock.requests.some((r) => /\/stop\//.test(r.path) && r.method === 'POST')).toBe(true);
    });
  });
});
