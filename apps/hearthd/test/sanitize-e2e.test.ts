import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { startFakeUpstream, startHearth } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

/*
 * 净化端到端（R06 M2 · 接入点 1）：走真实 gateway 的对话流——dsh 引擎把带内部编号的
 * 回复以 text 增量吐出，ConversationService 的 StreamSanitizer 必须在「发给主人」和
 * 「存档回复」两处都把它洗干净。后台任务正好复用同一条 send() 路径，用它可以端到端验证。
 */

const MAT = 'mat_0123456789abcdef0123456789abcdef';
const PA = 'pa_0123456789abcdef0123456789abcdef';
// 模型原话里塞两个内部 ID（一个方括号包裹、一个"确认编号："前缀），模拟引擎引用记录的情形。
const RAW_REPLY = `已建事务 [${MAT}] 交物业费，确认编号：${PA} 已提交`;

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;

const ID_LEAK = /\b[a-z]{2,4}_[0-9a-f]{8,}\b/;

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream(RAW_REPLY);
  cloud = await startFakeUpstream(RAW_REPLY);
  t = await startHearth({ home, cloud });
});

afterAll(async () => {
  await t.close();
  await home.close();
  await cloud.close();
});

const call = (method: 'GET' | 'POST', url: string, payload?: unknown) =>
  t.app.inject({
    method,
    url,
    headers: {
      authorization: `Bearer ${t.deviceToken}`,
      ...(payload !== undefined ? { 'content-type': 'application/json' } : {}),
    },
    payload: payload as Record<string, unknown> | undefined,
  });

describe('对话回复端到端净化', () => {
  it('后台任务复用 send()：结果与存档都不含内部编号，人话保留', async () => {
    const r = await call('POST', '/api/v1/tasks', { prompt: '交物业费这事办得怎么样了' });
    expect(r.statusCode).toBe(201);
    const task = r.json() as { id: string; conversationId: string };
    await t.ctx.tasks.drain();

    const done = (await call('GET', `/api/v1/tasks/${task.id}`)).json() as {
      status: string;
      result: string;
    };
    expect(done.status).toBe('done');
    // 关键：发给主人的文本被洗干净——没有内部编号，但"交物业费""已提交"这些人话还在。
    expect(done.result).not.toMatch(ID_LEAK);
    expect(done.result).not.toContain(MAT);
    expect(done.result).not.toContain(PA);
    expect(done.result).toContain('已建事务');
    expect(done.result).toContain('交物业费');
    expect(done.result).toContain('已提交');

    // 存档的 assistant 消息同样是净化后的版本（供后续上下文复用）。
    const msgs = (
      await call('GET', `/api/v1/conversations/${task.conversationId}/messages`)
    ).json() as { messages: Array<{ role: string; content: string }> };
    const assistant = msgs.messages.find((m) => m.role === 'assistant');
    expect(assistant?.content).not.toMatch(ID_LEAK);
    expect(assistant?.content).toContain('交物业费');
  });
});
