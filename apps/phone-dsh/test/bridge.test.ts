import type { AddressInfo } from 'node:net';
import type { Server } from 'node:http';
import { afterEach, describe, expect, it } from 'vitest';
import type { AgentEngine, EngineEvent, EngineTurn } from '@hearth/engine';
import { startBridge } from '../src/bridge.js';

/** 假引擎：回显输入与情境，便于断言桥的转发行为。 */
function fakeEngine(): AgentEngine & { turns: EngineTurn[] } {
  const turns: EngineTurn[] = [];
  return {
    id: 'phone-dsh',
    turns,
    capabilities: () => ({
      streaming: true,
      toolEvents: true,
      cancel: false,
      backgroundTasks: true,
      nativeMemory: false,
      nativeSkills: true,
      multimodalInput: true,
    }),
    health: () => Promise.resolve({ ok: true, detail: 'fake' }),
    verifyProvisioning: () => Promise.resolve({ engineId: 'phone-dsh', ok: true, checks: [] }),
    async *send(turn: EngineTurn): AsyncGenerator<EngineEvent> {
      turns.push(turn);
      yield { type: 'tool_call', id: 'c1', name: 'finance_query' };
      yield { type: 'tool_result', id: 'c1', ok: true };
      yield { type: 'text', delta: `收到：${turn.input}` };
      yield { type: 'done' };
    },
  };
}

let server: Server | undefined;
afterEach(() => new Promise<void>((r) => (server ? server.close(() => r()) : r())));

async function boot(context?: (i: string) => Promise<string | undefined>) {
  const engine = fakeEngine();
  server = await startBridge({ engine, secret: 'test-secret', port: 0, context });
  const { port } = server.address() as AddressInfo;
  return { engine, base: `http://127.0.0.1:${port}` };
}

describe('手机端 DeepSeek Harness 桥', () => {
  it('密钥错误返回 401；健康检查返回引擎状态', async () => {
    const { base } = await boot();
    expect((await fetch(`${base}/health`)).status).toBe(401);
    const ok = await fetch(`${base}/health`, { headers: { authorization: 'Bearer test-secret' } });
    expect(await ok.json()).toMatchObject({ ok: true, engine: 'phone-dsh' });
  });

  it('一轮对话：SSE 事件与 Hearth 对话接口相同；情境与历史转交给引擎', async () => {
    const { base, engine } = await boot(() =>
      Promise.resolve('[hearth:private]\n- 重点目标：不错过还款日'),
    );
    const res = await fetch(`${base}/turn`, {
      method: 'POST',
      headers: { authorization: 'Bearer test-secret', 'content-type': 'application/json' },
      body: JSON.stringify({
        conversationId: 'cnv_1',
        input: '这周要还什么',
        history: [{ role: 'user', content: '你好' }],
      }),
    });
    expect(res.headers.get('content-type')).toContain('text/event-stream');
    const text = await res.text();
    const events = text
      .split('\n\n')
      .filter((b) => b.includes('data:'))
      .map(
        (b) =>
          JSON.parse(
            b
              .split('\n')
              .find((l) => l.startsWith('data:'))
              ?.slice(5) ?? '{}',
          ) as EngineEvent,
      );
    expect(events.map((e) => e.type)).toEqual(['tool_call', 'tool_result', 'text', 'done']);
    expect(engine.turns[0]).toMatchObject({
      conversationId: 'cnv_1',
      input: '这周要还什么',
      history: [{ role: 'user', content: '你好' }],
      context: '[hearth:private]\n- 重点目标：不错过还款日',
    });
  });

  it('家里连不上（情境获取失败）时照常对话', async () => {
    const { base, engine } = await boot(() => Promise.reject(new Error('offline')));
    const res = await fetch(`${base}/turn`, {
      method: 'POST',
      headers: { authorization: 'Bearer test-secret', 'content-type': 'application/json' },
      body: JSON.stringify({ conversationId: 'cnv_2', input: '你好' }),
    });
    expect(await res.text()).toContain('收到：你好');
    expect(engine.turns[0]?.context).toBeUndefined();
  });

  it('参数错误返回 400', async () => {
    const { base } = await boot();
    const res = await fetch(`${base}/turn`, {
      method: 'POST',
      headers: { authorization: 'Bearer test-secret', 'content-type': 'application/json' },
      body: JSON.stringify({ input: '' }),
    });
    expect(res.status).toBe(400);
  });
});
