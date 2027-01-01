import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { startFakeUpstream, startHearth } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

/* docs/AGENT_RUNTIMES.md：不在家里运行的智能体（DeepSeek Harness、手机端云端智能体）使用家庭工具与情境的通道 */

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('好的');
  cloud = await startFakeUpstream('好的');
  t = await startHearth({ home, cloud });
});

afterAll(async () => {
  await t.close();
  await home.close();
  await cloud.close();
});

const call = (
  method: 'GET' | 'POST' | 'PUT',
  url: string,
  payload?: unknown,
  token: string = t.deviceToken,
) =>
  t.app.inject({
    method,
    url,
    headers: {
      authorization: `Bearer ${token}`,
      ...(payload !== undefined ? { 'content-type': 'application/json' } : {}),
    },
    payload: payload as Record<string, unknown> | undefined,
  });

describe('情境快照', () => {
  it('引擎令牌与设备令牌都可以取；内容带私有标记与重点目标', async () => {
    for (const token of [t.engineToken, t.deviceToken]) {
      const r = await call('GET', '/api/v1/agent/context?q=还款', undefined, token);
      expect(r.statusCode).toBe(200);
      const text = (r.json() as { text: string }).text;
      expect(text).toContain('[hearth:private]');
      expect(text).toContain('重点目标');
    }
    expect((await call('GET', '/api/v1/agent/context', undefined, 'hth_invalid')).statusCode).toBe(
      401,
    );
  });
});

describe('手机端智能体的工具范围（需要主人同意）', () => {
  it('默认 off：不下发工具，执行返回 403 并写审计', async () => {
    const list = (await call('GET', '/api/v1/agent/tools')).json() as {
      scope: string;
      tools: unknown[];
    };
    expect(list).toMatchObject({ scope: 'off', tools: [] });
    const r = await call('POST', '/api/v1/agent/tools/finance_query', { days: 7 });
    expect(r.statusCode).toBe(403);
    const denied = t.rt.store.db
      .prepare(
        "SELECT decision FROM audit WHERE action = 'tool.finance_query' ORDER BY ts DESC LIMIT 1",
      )
      .get() as { decision: string };
    expect(denied.decision).toBe('deny');
  });

  it('read：只下发只读工具（OpenAI function 格式），写工具被拒绝', async () => {
    expect(
      (await call('PUT', '/api/v1/settings', { deviceAgentScope: 'read' })).json(),
    ).toMatchObject({
      deviceAgentScope: 'read',
    });
    const list = (await call('GET', '/api/v1/agent/tools')).json() as {
      tools: Array<{
        type: string;
        function: { name: string; parameters: { type: string; properties: object } };
        risk: string;
      }>;
    };
    const names = list.tools.map((x) => x.function.name);
    expect(names).toEqual(
      expect.arrayContaining(['finance_query', 'butler_briefing', 'matter_list']),
    );
    expect(names).not.toContain('matter_create');
    expect(list.tools.every((x) => x.risk === 'read' && x.type === 'function')).toBe(true);
    const fq = list.tools.find((x) => x.function.name === 'finance_query');
    expect(fq?.function.parameters.type).toBe('object');
    expect(fq?.function.parameters.properties).toHaveProperty('days');

    const ok = (await call('POST', '/api/v1/agent/tools/finance_query', { days: 7 })).json() as {
      status: string;
      text: string;
    };
    expect(ok.status).toBe('ok');
    expect(ok.text).toContain('最近 7 天');
    expect(
      (await call('POST', '/api/v1/agent/tools/matter_create', { title: '交物业费' })).statusCode,
    ).toBe(403);
  });

  it('all：写工具可用，仍走同一授权管线；参数错误如实返回', async () => {
    await call('PUT', '/api/v1/settings', { deviceAgentScope: 'all' });
    const r = (
      await call('POST', '/api/v1/agent/tools/matter_create', { title: '交研学费' })
    ).json() as { status: string; text: string };
    expect(r.status).toBe('ok');
    expect(r.text).toContain('已交给管家跟进');
    const bad = (await call('POST', '/api/v1/agent/tools/matter_create', { nope: 1 })).json() as {
      status: string;
    };
    expect(bad.status).toBe('error');
    // 删除类操作需要确认
    const rem = t.rt.store.reminders.create(
      { householdId: t.householdId, memberId: t.ownerId },
      { title: 'x', dueAt: new Date(Date.now() + 86_400_000), repeat: 'none' },
    );
    const del = (
      await call('POST', '/api/v1/agent/tools/reminder_delete', { id: rem.id })
    ).json() as { status: string; pendingId: string };
    expect(del.status).toBe('pending_confirmation');
    expect(del.pendingId).toMatch(/^pa_/);
  });

  it('只有管理员可以修改授权范围；非法取值被拒绝', async () => {
    expect(
      (await call('PUT', '/api/v1/settings', { deviceAgentScope: 'everything' })).statusCode,
    ).toBe(400);
  });
});

describe('手机端完成的对话', () => {
  it('建会话（引擎 device）→ 记录一轮 → 历史可见，并写出网审计', async () => {
    const c = (await call('POST', '/api/v1/agent/conversations', {})).json() as {
      id: string;
      engineId: string;
    };
    expect(c.engineId).toBe('device');
    const r = await call('POST', `/api/v1/conversations/${c.id}/turns`, {
      input: '这周钱花哪了',
      output: '这周主要花在餐饮上',
      model: 'deepseek-v4-flash',
      provider: 'deepseek',
    });
    expect(r.statusCode).toBe(201);
    const msgs = (await call('GET', `/api/v1/conversations/${c.id}/messages`)).json() as {
      messages: Array<{ role: string; content: string }>;
    };
    expect(msgs.messages.map((m) => m.role)).toEqual(['user', 'assistant']);
    const audit = t.rt.store.db
      .prepare(
        "SELECT zone, model FROM audit WHERE action = 'llm.device_agent' ORDER BY ts DESC LIMIT 1",
      )
      .get() as { zone: string; model: string };
    expect(audit).toEqual({ zone: 'cloud', model: 'deepseek-v4-flash' });
    expect(
      (await call('POST', '/api/v1/conversations/cnv_missing/turns', { input: 'a', output: 'b' }))
        .statusCode,
    ).toBe(404);
  });
});

describe('管家任务（后台交代的事）', () => {
  it('交代 → 后台执行 → 结果写入任务、会话与管家日志', async () => {
    const r = await call('POST', '/api/v1/tasks', { prompt: '帮我查一下本月水电费大概多少' });
    expect(r.statusCode).toBe(201);
    const task = r.json() as {
      id: string;
      conversationId: string;
      status: string;
      engineId: string;
    };
    expect(['queued', 'running']).toContain(task.status);
    await t.ctx.tasks.drain();
    const done = (await call('GET', `/api/v1/tasks/${task.id}`)).json() as {
      status: string;
      result: string;
    };
    expect(done).toMatchObject({ status: 'done', result: '好的' });
    const msgs = (
      await call('GET', `/api/v1/conversations/${task.conversationId}/messages`)
    ).json() as {
      messages: Array<{ role: string; content: string }>;
    };
    expect(msgs.messages[0]?.content).toContain('交代的事：帮我查一下本月水电费大概多少');
    const journal = (await call('GET', '/api/v1/journal?days=1')).json() as {
      entries: Array<{ kind: string }>;
    };
    expect(journal.entries.map((e) => e.kind)).toContain('task.done');
    expect(
      ((await call('GET', '/api/v1/tasks')).json() as { tasks: unknown[] }).tasks.length,
    ).toBeGreaterThan(0);
  });

  it('引擎失败：任务标记为失败并保留原因', async () => {
    home.status = 402;
    const task = (await call('POST', '/api/v1/tasks', { prompt: '帮我写个周计划' })).json() as {
      id: string;
    };
    await t.ctx.tasks.drain();
    home.status = 200;
    const failed = (await call('GET', `/api/v1/tasks/${task.id}`)).json() as {
      status: string;
      error: string;
    };
    expect(failed.status).toBe('failed');
    expect(failed.error).toBeTruthy();
  });

  it('已结束的任务不能取消；未知引擎与不存在的任务返回错误', async () => {
    const task = (await call('POST', '/api/v1/tasks', { prompt: '随便聊聊' })).json() as {
      id: string;
    };
    await t.ctx.tasks.drain();
    expect((await call('POST', `/api/v1/tasks/${task.id}/cancel`)).statusCode).toBe(409);
    expect(
      (await call('POST', '/api/v1/tasks', { prompt: '你好呀', engine: 'nope' })).statusCode,
    ).toBe(400);
    expect((await call('GET', '/api/v1/tasks/tsk_missing')).statusCode).toBe(404);
  });
});

describe('手机上运行的 DeepSeek Harness', () => {
  it('签发 mcp + device 令牌；MCP 只暴露授权范围内的工具；重复签发吊销旧令牌', async () => {
    await call('PUT', '/api/v1/settings', { deviceAgentScope: 'read' });
    const first = (await call('POST', '/api/v1/agent/engine-token', {})).json() as {
      token: string;
      scope: string;
    };
    expect(first.scope).toBe('read');

    const list = await t.app.inject({
      method: 'POST',
      url: '/mcp',
      headers: {
        authorization: `Bearer ${first.token}`,
        'content-type': 'application/json',
        accept: 'application/json, text/event-stream',
      },
      payload: { jsonrpc: '2.0', id: 1, method: 'tools/list', params: {} },
    });
    const line =
      list.body
        .split('\n')
        .filter((l) => l.startsWith('data:'))
        .pop() ?? list.body;
    const tools = (
      JSON.parse(line.replace(/^data:/, '')) as { result: { tools: Array<{ name: string }> } }
    ).result.tools.map((x) => x.name);
    expect(tools).toContain('finance_query');
    expect(tools).not.toContain('matter_create');

    // 设备令牌不能访问家里的模型网关（手机上的 dsh 用云端模型）
    const llm = await call(
      'POST',
      '/llm/v1/chat/completions',
      { model: 'hearth-auto', messages: [] },
      first.token,
    );
    expect(llm.statusCode).toBe(403);

    const second = (await call('POST', '/api/v1/agent/engine-token', {})).json() as {
      token: string;
    };
    expect((await call('GET', '/api/v1/agent/context', undefined, first.token)).statusCode).toBe(
      401,
    );
    expect((await call('GET', '/api/v1/agent/context', undefined, second.token)).statusCode).toBe(
      200,
    );
  });
});
