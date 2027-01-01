import { spawn } from 'node:child_process';
import { resolve } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { DshEngine, stripMcpPrefix } from '../src/index.js';
import type { EngineEvent, EngineTurn } from '../src/index.js';

const FAKE = resolve(import.meta.dirname, 'fixtures/fake-dsh.mjs');
const logger = createLogger({ level: 'silent' });
let engines: DshEngine[] = [];

function engine(
  env: Record<string, string> = {},
  timeoutMs = 5000,
  onSessionLost?: (conversationId: string) => void,
  onSessionRebuilt?: (conversationId: string, newSessionId: string) => void,
): DshEngine {
  const e = new DshEngine({
    id: 'dsh',
    command: 'node',
    profile: 'sdk',
    args: [],
    cwd: process.cwd(),
    provider: 'deepseek-official',
    model: 'deepseek-v4-flash',
    env: {},
    timeoutMs,
    logger,
    hearthMcpUrl: 'http://127.0.0.1:8700/mcp',
    onSessionLost,
    onSessionRebuilt,
    spawnProcess: () =>
      spawn(process.execPath, [FAKE], {
        stdio: ['pipe', 'pipe', 'pipe'],
        env: { ...process.env, ...env },
      }),
  });
  engines.push(e);
  return e;
}

const turn = (
  input: string,
  conversationId = 'cnv_1',
  history: EngineTurn['history'] = [],
): EngineTurn => ({
  memberId: 'mbr_1',
  conversationId,
  origin: 'user',
  history,
  input,
  context: '[hearth:private]\n- 现在：2026-09-29 10:00',
});

async function collect(
  e: DshEngine,
  t: EngineTurn,
  signal = new AbortController().signal,
): Promise<EngineEvent[]> {
  const out: EngineEvent[] = [];
  for await (const ev of e.send(t, signal)) out.push(ev);
  return out;
}

afterEach(() => {
  for (const e of engines) e.stop();
  engines = [];
});

// 每个用例会启动真实的 node 子进程，全量并行时较慢
describe('DeepSeek Harness 适配器（dsh-sdk-protocol）', { timeout: 20_000 }, () => {
  it('握手：服务名正确时 provisioning 通过', async () => {
    const r = await engine().verifyProvisioning();
    expect(r.checks.find((c) => c.id === 'handshake')).toMatchObject({ ok: true });
    expect(r.ok).toBe(true);
  });

  it('自带工具与 MCP 接入靠人工核对：记为 ? 不算失败', async () => {
    const r = await engine().verifyProvisioning();
    expect(r.checks.find((c) => c.id === 'builtin_tools')).toMatchObject({
      ok: null,
      detail: expect.stringContaining('终端'),
    });
    expect(r.checks.find((c) => c.id === 'mcp')?.ok).toBe(null);
    expect(r.checks.find((c) => c.id === 'model_route')?.ok).toBe(null);
  });

  it('握手失败：返回可读的错误，不抛异常', async () => {
    const h = await engine({ FAKE_DSH_FAIL_INIT: '1' }).health();
    expect(h.ok).toBe(false);
    expect(h.detail).toContain('unknown provider route');
  });

  it('普通对话：只取 text 块（不含推理），以 done 结束；忽略入队前的 idle', async () => {
    const events = await collect(engine(), turn('你好'));
    expect(events).toEqual([
      { type: 'text', delta: '收到：你好' },
      { type: 'done', usage: { inputTokens: 50, outputTokens: 5 } },
    ]);
  });

  it('工具调用：mcp__hearth__ 前缀去掉，参数解析为对象', async () => {
    const events = await collect(engine(), turn('帮我记 tool'));
    expect(events[0]).toEqual({
      type: 'tool_call',
      id: 'call_1',
      name: 'matter_create',
      args: { title: '交研学费' },
    });
    expect(events[1]).toMatchObject({ type: 'tool_result', id: 'call_1', ok: true });
    expect(events[2]).toEqual({ type: 'text', delta: '已交给管家跟进' });
    expect(events.at(-1)?.type).toBe('done');
  });

  it('dsh 报错：转换为可重试的 error 事件', async () => {
    const events = await collect(engine(), turn('fail'));
    expect(events.at(-1)).toMatchObject({
      type: 'error',
      code: 'HTTP_402',
      message: 'Insufficient Balance',
      retryable: true,
    });
  });

  it('情境快照每轮都带；Hearth 的历史只在首次进入会话时带上', async () => {
    const e = engine();
    const history = [
      { role: 'user' as const, content: '老婆对芒果过敏' },
      { role: 'assistant' as const, content: '记住了' },
    ];
    const first = await collect(e, turn('今天吃什么', 'cnv_2', history));
    // fake 回显最后一行：说明本轮输入放在最后
    expect(first[0]).toEqual({ type: 'text', delta: '收到：今天吃什么' });
    const second = await collect(e, turn('那明天呢', 'cnv_2', history));
    expect(second[0]).toEqual({ type: 'text', delta: '收到：那明天呢' });
  });

  it('超时：返回 engine_timeout', async () => {
    const events = await collect(engine({}, 300), turn('hang'));
    expect(events.at(-1)).toMatchObject({ type: 'error', code: 'engine_timeout' });
  });

  it('取消：停止转发并重启子进程，下一轮照常可用', async () => {
    const e = engine();
    const ac = new AbortController();
    const pending = collect(e, turn('hang', 'cnv_3'), ac.signal);
    setTimeout(() => ac.abort(), 100);
    await pending;
    const next = await collect(e, turn('还在吗', 'cnv_3'));
    expect(next[0]).toEqual({ type: 'text', delta: '收到：还在吗' });
  });

  it('同一会话的并发请求按顺序执行', async () => {
    const e = engine();
    const [a, b] = await Promise.all([
      collect(e, turn('一', 'cnv_4')),
      collect(e, turn('二', 'cnv_4')),
    ]);
    expect(a[0]).toEqual({ type: 'text', delta: '收到：一' });
    expect(b[0]).toEqual({ type: 'text', delta: '收到：二' });
  });

  it('工具名前缀', () => {
    expect(stripMcpPrefix('mcp__hearth__matter_create')).toBe('matter_create');
    expect(stripMcpPrefix('mcp__my-home__goal_log')).toBe('goal_log');
    expect(stripMcpPrefix('bash')).toBe('bash');
  });

  it('子进程崩溃：立刻报错而不干等到超时，下一轮自动重启照常用', async () => {
    // 超时设得很长：如果适配器还在干等，这一条会拖到 20s 而因用例超时失败
    const e = engine({}, 15_000);
    const t0 = Date.now();
    const crashed = await collect(e, turn('crash', 'cnv_6'));
    expect(Date.now() - t0).toBeLessThan(3000);
    expect(crashed.at(-1)).toMatchObject({ type: 'error', code: 'engine_unavailable', retryable: true });

    const next = await collect(e, turn('还在吗', 'cnv_6'));
    expect(next[0]).toEqual({ type: 'text', delta: '收到：还在吗' });
  });

  it('续接撞上“会话不存在”：上报映射失效并带历史重试一次', async () => {
    const lost: string[] = [];
    const e = engine({ FAKE_DSH_REQUIRE_HISTORY: '1' }, 5000, (id) => lost.push(id));
    const history = [
      { role: 'user' as const, content: '老婆对芒果过敏' },
      { role: 'assistant' as const, content: '记住了' },
    ];
    // Hearth 有会话映射 → 认为引擎自己带着历史，首轮不带 earlier-conversation
    const events = await collect(e, { ...turn('那明天呢', 'cnv_7', history), resumed: true });
    // 重建走新 key，不再清映射（onSessionLost 仅在连新 key 也失败时调）
    expect(lost).toEqual([]);
    // 重试时带上了历史，本轮正常完成，主人看不到中间那次报错
    expect(events).toEqual([
      { type: 'text', delta: '收到：那明天呢' },
      { type: 'done', usage: { inputTokens: 50, outputTokens: 5 } },
    ]);
    expect(events.some((ev) => ev.type === 'error')).toBe(false);
  });

  it('重试仍建不起来（新 key 也不在历史下放行）：报 engine_session_gone，不无限重试', async () => {
    const e = engine({ FAKE_DSH_REQUIRE_HISTORY: '1' }, 5000, () => undefined);
    // 没有历史时两次都带不上 earlier-conversation，于是两次都撞墙
    const events = await collect(e, { ...turn('那明天呢', 'cnv_8'), resumed: true });
    expect(events.at(-1)).toMatchObject({
      type: 'error',
      code: 'engine_session_gone',
      retryable: true,
    });
  });

  it('D1 取消中毒：旧 key 撞 "already exists" → 换新 dsh key 带历史重建，恢复正常', async () => {
    const lost: string[] = [];
    const rebuilt: Array<[string, string]> = [];
    // 只有 cnv_9 这个旧 key 被中毒；任何不在这个名单里的新 key 都能正常建成
    const e = engine(
      { FAKE_DSH_ALREADY_EXISTS: 'cnv_9' },
      5000,
      (id) => lost.push(id),
      (conv, sid) => rebuilt.push([conv, sid]),
    );
    const history = [
      { role: 'user' as const, content: '老婆对芒果过敏' },
      { role: 'assistant' as const, content: '记住了' },
    ];
    // resumed=true、engineSessionId 缺省=conversationId=cnv_9 → 首轮 create 撞 already exists
    const events = await collect(e, { ...turn('那明天呢', 'cnv_9', history), resumed: true });
    // 重建上报了一个 != cnv_9 的新 key（供 Hearth 持久化）；本轮成功所以不清映射
    expect(lost).toEqual([]);
    expect(rebuilt).toHaveLength(1);
    const [conv, newKey] = rebuilt[0] ?? [];
    expect(conv).toBe('cnv_9');
    expect(newKey).toBeTruthy();
    expect(newKey).not.toBe('cnv_9');
    expect(newKey!.startsWith('cnv_9-r')).toBe(true);
    // 新 key 不在中毒名单 → 带历史建成，本轮正常完成，主人看不到中间那次报错
    expect(events).toEqual([
      { type: 'text', delta: '收到：那明天呢' },
      { type: 'done', usage: { inputTokens: 50, outputTokens: 5 } },
    ]);
    expect(events.some((ev) => ev.type === 'error')).toBe(false);
  });

  it('D1 后续轮：用已持久化的新 key 续接，不再撞 already exists', async () => {
    const rebuilt: Array<[string, string]> = [];
    const e = engine(
      { FAKE_DSH_ALREADY_EXISTS: 'cnv_9' },
      5000,
      () => undefined,
      (conv, sid) => rebuilt.push([conv, sid]),
    );
    const history = [{ role: 'user' as const, content: '老婆对芒果过敏' }];
    // engineSessionId 已是上次重建后的新 key（不在中毒名单）→ 首轮直接建成，不触发重建
    const events = await collect(e, {
      ...turn('再说一遍', 'cnv_9', history),
      resumed: true,
      engineSessionId: 'cnv_9-rabc123',
    });
    expect(rebuilt).toEqual([]); // 无需重建
    expect(events[0]).toEqual({ type: 'text', delta: '收到：再说一遍' });
  });
});
