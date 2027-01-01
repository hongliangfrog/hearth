import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { mcpCall, startFakeUpstream, startHearth, toolText } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('来自家里的回答');
  cloud = await startFakeUpstream('来自云端的回答');
  t = await startHearth({
    home,
    cloud,
    privacy: { defaultUserSensitivity: 'public', systemMessages: 'inspect' },
  });
});

afterAll(async () => {
  await t.close();
  await home.close();
  await cloud.close();
});

beforeEach(() => {
  home.requests.length = 0;
  cloud.requests.length = 0;
  home.up = true;
  cloud.up = true;
  // 每个用例开始时两个来源都视为健康，避免前一个用例的故障标记影响路由
  for (const p of t.models.providers.values()) t.models.markHealthy(p);
});

const chat = (token: string, body: Record<string, unknown>, headers: Record<string, string> = {}) =>
  t.app.inject({
    method: 'POST',
    url: '/llm/v1/chat/completions',
    headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json', ...headers },
    payload: body,
  });

describe('鉴权', () => {
  it('没有令牌一律 401', async () => {
    for (const [method, url] of [
      ['GET', '/api/v1/me'],
      ['POST', '/mcp'],
      ['POST', '/llm/v1/chat/completions'],
      ['GET', '/llm/v1/models'],
    ] as const) {
      const res = await t.app.inject({ method, url, payload: method === 'POST' ? {} : undefined });
      expect(res.statusCode, `${method} ${url}`).toBe(401);
    }
  });

  it('作用域不对一律 403：设备令牌不能调模型和工具，引擎令牌不能调 /api/v1', async () => {
    expect(
      (await chat(t.deviceToken, { messages: [{ role: 'user', content: 'hi' }] })).statusCode,
    ).toBe(403);
    const mcp = await t.app.inject({
      method: 'POST',
      url: '/mcp',
      headers: { authorization: `Bearer ${t.deviceToken}` },
      payload: {},
    });
    expect(mcp.statusCode).toBe(403);
    const api = await t.app.inject({
      method: 'GET',
      url: '/api/v1/me',
      headers: { authorization: `Bearer ${t.engineToken}` },
    });
    expect(api.statusCode).toBe(403);
  });

  it('伪造和吊销的令牌 401', async () => {
    const fake = await t.app.inject({
      method: 'GET',
      url: '/api/v1/me',
      headers: { authorization: 'Bearer hth_fake' },
    });
    expect(fake.statusCode).toBe(401);

    const { id, token } = t.rt.store.tokens.issue({
      kind: 'device',
      householdId: t.householdId,
      memberId: t.ownerId,
      label: 'tmp',
      scopes: ['api'],
    });
    const ok = await t.app.inject({
      method: 'GET',
      url: '/api/v1/me',
      headers: { authorization: `Bearer ${token}` },
    });
    expect(ok.statusCode).toBe(200);
    t.rt.store.tokens.revoke(id);
    const revoked = await t.app.inject({
      method: 'GET',
      url: '/api/v1/me',
      headers: { authorization: `Bearer ${token}` },
    });
    expect(revoked.statusCode).toBe(401);
  });

  it('/healthz 无需鉴权', async () => {
    expect((await t.app.inject({ method: 'GET', url: '/healthz' })).json()).toEqual({ ok: true });
  });

  it('运行位置是 phone 时，/healthz 多回 App 状态页要用的几个字段（W12.2）', async () => {
    const p = await startHearth({ home, cloud, runtimeKind: 'phone' });
    try {
      const body = (await p.app.inject({ method: 'GET', url: '/healthz' })).json() as Record<
        string,
        unknown
      >;
      // 字段名与 scripts/phone/hearth-phone status 一致，解析端在 TermuxLogic.kt 的 HealthProbe
      expect(body['ok']).toBe(true);
      expect(body['running']).toBe(true);
      expect(typeof body['pid']).toBe('number');
      expect(typeof body['uptimeSec']).toBe('number');
      expect(typeof body['port']).toBe('number');
      expect(typeof body['version']).toBe('string');
      // 只有本机这一档多回字段；无论哪档都不许出现令牌与密钥
      expect(JSON.stringify(body)).not.toMatch(/token|secret/i);
    } finally {
      await p.close();
    }
  });
});

describe('模型网关：信任区路由', () => {
  it('通用问题可以走云端（按偏好顺序）', async () => {
    const res = await chat(t.engineToken, {
      model: 'hearth-auto',
      messages: [{ role: 'user', content: '讲个笑话' }],
    });
    expect(res.statusCode).toBe(200);
    expect(res.headers['x-hearth-zone']).toBe('cloud');
    expect(cloud.requests).toHaveLength(1);
    expect(cloud.requests[0]?.body['model']).toBe('cloud-model');
  });

  it('含个人信息只走家里，即使云端排在前面', async () => {
    const res = await chat(t.engineToken, {
      model: 'hearth-auto',
      messages: [{ role: 'user', content: '我老婆的体检报告血糖偏高怎么办' }],
    });
    expect(res.statusCode).toBe(200);
    expect(res.headers['x-hearth-zone']).toBe('home');
    expect(cloud.requests).toHaveLength(0);
    expect(home.requests).toHaveLength(1);
  });

  it('工具返回结果只走家里', async () => {
    await chat(t.engineToken, {
      messages: [
        { role: 'user', content: '天气' },
        { role: 'tool', tool_call_id: '1', content: '晴' },
      ],
    });
    expect(cloud.requests).toHaveLength(0);
  });

  it('secret 内容在转发前打码', async () => {
    await chat(t.engineToken, {
      messages: [{ role: 'user', content: '身份证 11010519491231002X 帮我记一下' }],
    });
    const sent = JSON.stringify(home.requests[0]?.body);
    expect(sent).not.toContain('11010519491231002X');
    expect(cloud.requests).toHaveLength(0);
  });

  it('本地不可用时 private 请求直接失败，绝不降级到云端', async () => {
    home.up = false;
    const res = await chat(t.engineToken, {
      messages: [{ role: 'user', content: '我的房贷还剩多少' }],
    });
    expect(res.statusCode).toBe(502);
    expect(cloud.requests).toHaveLength(0);
    home.up = true;
  });

  it('云端余额不足（402）时回退到本地，并在一段时间内避开该来源', async () => {
    cloud.status = 402;
    const first = await chat(t.engineToken, { messages: [{ role: 'user', content: '讲个笑话' }] });
    expect(first.statusCode).toBe(200);
    expect(first.headers['x-hearth-zone']).toBe('home');
    const cloudCalls = cloud.requests.length;
    const second = await chat(t.engineToken, { messages: [{ role: 'user', content: '再讲一个' }] });
    expect(second.headers['x-hearth-zone']).toBe('home');
    // 已被标记为不可用，排在最后：本地成功后不会再去撞云端
    expect(cloud.requests.length).toBe(cloudCalls);
    cloud.status = 200;
    // 恢复云端的健康状态，避免影响后续用例
    const provider = t.models.providers.get('cloud');
    if (provider) t.models.markHealthy(provider);
  });

  it('引擎传入非虚拟模型名时按默认别名路由（不能借模型名绕过规则）', async () => {
    await chat(t.engineToken, {
      model: 'cloud-model',
      messages: [{ role: 'user', content: '我的房贷' }],
    });
    expect(cloud.requests).toHaveLength(0);
  });

  it('上游收到的是模型来源的 Key，不是 Hearth 令牌', async () => {
    await chat(t.engineToken, { messages: [{ role: 'user', content: '讲个笑话' }] });
    const auth = cloud.requests[0]?.authorization ?? home.requests[0]?.authorization;
    expect(auth ?? '').not.toContain(t.engineToken);
  });

  it('流式请求透传 SSE，并记录 token 用量到审计', async () => {
    const res = await chat(t.engineToken, {
      stream: true,
      messages: [{ role: 'user', content: '我家的地址是' }],
    });
    expect(res.statusCode).toBe(200);
    expect(res.body).toContain('来自家里的回答');
    const entry = t.rt.store.audit.list(t.householdId, { action: 'llm.request', limit: 1 })[0];
    expect(entry).toMatchObject({ zone: 'home', tokensIn: 10, tokensOut: 5, decision: 'ok' });
  });

  it('每次请求写审计，且不含内容', async () => {
    await chat(t.engineToken, { messages: [{ role: 'user', content: '我老婆对芒果过敏' }] });
    const entry = t.rt.store.audit.list(t.householdId, { action: 'llm.request', limit: 1 })[0];
    expect(entry?.sensitivity).toBe('private');
    expect(JSON.stringify(entry)).not.toContain('芒果');
  });
});

describe('MCP 工具', () => {
  it('列出工具', async () => {
    const { json } = await mcpCall(t, 'tools/list', {});
    const tools = (json?.['result'] as { tools: Array<{ name: string }> }).tools.map((x) => x.name);
    expect(tools).toEqual(
      expect.arrayContaining([
        'memory_save',
        'memory_search',
        'reminder_create',
        'reminder_delete',
      ]),
    );
  });

  it('保存并检索记忆（中文短词与长词）', async () => {
    const saved = await mcpCall(t, 'tools/call', {
      name: 'memory_save',
      arguments: { content: '老婆对芒果过敏', tags: ['健康'] },
    });
    expect(toolText(saved.json)).toContain('已记住');

    const short = await mcpCall(t, 'tools/call', {
      name: 'memory_search',
      arguments: { query: '芒果' },
    });
    expect(toolText(short.json)).toContain('老婆对芒果过敏');
    const long = await mcpCall(t, 'tools/call', {
      name: 'memory_search',
      arguments: { query: '芒果过敏' },
    });
    expect(toolText(long.json)).toContain('老婆对芒果过敏');
    expect(toolText(long.json)).toContain('[hearth:private]');
  });

  it('创建提醒：本地时间按家庭时区', async () => {
    const r = await mcpCall(t, 'tools/call', {
      name: 'reminder_create',
      arguments: { title: '交物业费', due: '2030-10-01 09:00', repeat: 'monthly' },
    });
    expect(toolText(r.json)).toContain('2030-10-01 09:00');
    const saved = t.rt.store.reminders.list({ householdId: t.householdId, memberId: t.ownerId });
    expect(saved.find((x) => x.title === '交物业费')?.dueAt).toBe('2030-10-01T01:00:00.000Z');
  });

  it('参数不符合 schema：返回 JSON-RPC 参数错误', async () => {
    const r = await mcpCall(t, 'tools/call', {
      name: 'reminder_create',
      arguments: { title: 'x', due: '明天' },
    });
    expect((r.json?.['error'] as { code?: number } | undefined)?.code).toBe(-32602);
  });

  it('业务校验失败：返回可读说明（isError），便于模型修正后重试', async () => {
    const r = await mcpCall(t, 'tools/call', {
      name: 'reminder_create',
      arguments: { title: 'x', due: 'next friday 9am' },
    });
    const result = r.json?.['result'] as { isError?: boolean } | undefined;
    expect(result?.isError).toBe(true);
    expect(toolText(r.json)).toContain('无法识别的时间');
  });

  it('删除需要确认；确认前不执行，确认后只执行一次', async () => {
    const reminder = t.rt.store.reminders.create(
      { householdId: t.householdId, memberId: t.ownerId },
      { title: '待删除', dueAt: new Date('2030-01-01T00:00:00Z'), repeat: 'none' },
    );
    const r = await mcpCall(t, 'tools/call', {
      name: 'reminder_delete',
      arguments: { id: reminder.id },
    });
    expect(toolText(r.json)).toContain('需要用户确认');
    expect(
      t.rt.store.reminders.get({ householdId: t.householdId, memberId: t.ownerId }, reminder.id),
    ).toBeDefined();

    const inbox = await t.app.inject({
      method: 'GET',
      url: '/api/v1/inbox',
      headers: { authorization: `Bearer ${t.deviceToken}` },
    });
    const pending = (
      inbox.json() as { confirmations: Array<{ id: string; tool: string }> }
    ).confirmations.find((p) => p.tool === 'reminder_delete');
    expect(pending).toBeDefined();

    const approve = () =>
      t.app.inject({
        method: 'POST',
        url: `/api/v1/confirmations/${pending?.id}`,
        headers: { authorization: `Bearer ${t.deviceToken}`, 'content-type': 'application/json' },
        payload: { approve: true },
      });
    const first = await approve();
    expect(first.json()).toMatchObject({ status: 'approved' });
    expect(
      t.rt.store.reminders.get({ householdId: t.householdId, memberId: t.ownerId }, reminder.id),
    ).toBeUndefined();
    expect((await approve()).statusCode).toBe(409);
  });

  it('工具调用写审计', async () => {
    const entries = t.rt.store.audit.list(t.householdId, { action: 'tool.', limit: 50 });
    expect(entries.some((e) => e.action === 'tool.memory_save' && e.decision === 'ok')).toBe(true);
    expect(
      entries.some((e) => e.action === 'tool.reminder_delete' && e.decision === 'confirm'),
    ).toBe(true);
  });
});

describe('/api/v1', () => {
  const auth = () => ({ authorization: `Bearer ${t.deviceToken}` });

  it('对话：流式返回并保存记录', async () => {
    const created = await t.app.inject({
      method: 'POST',
      url: '/api/v1/conversations',
      headers: auth(),
      payload: {},
    });
    expect(created.statusCode).toBe(201);
    const id = (created.json() as { id: string; engineId: string }).id;

    const res = await t.app.inject({
      method: 'POST',
      url: `/api/v1/conversations/${id}/messages`,
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { content: '你好' },
    });
    expect(res.headers['content-type']).toContain('text/event-stream');
    expect(res.body).toContain('event: text');
    expect(res.body).toContain('event: done');

    const msgs = await t.app.inject({
      method: 'GET',
      url: `/api/v1/conversations/${id}/messages`,
      headers: auth(),
    });
    const list = (msgs.json() as { messages: Array<{ role: string; content: string }> }).messages;
    expect(list.map((m) => m.role)).toEqual(['user', 'assistant']);
    expect(list[1]?.content).toBe('来自家里的回答');
  });

  it('对话时把相关记忆注入给引擎', async () => {
    const created = await t.app.inject({
      method: 'POST',
      url: '/api/v1/conversations',
      headers: auth(),
      payload: {},
    });
    const id = (created.json() as { id: string }).id;
    home.requests.length = 0;
    await t.app.inject({
      method: 'POST',
      url: `/api/v1/conversations/${id}/messages`,
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { content: '芒果' },
    });
    const system = (
      home.requests[0]?.body['messages'] as Array<{ role: string; content: string }>
    )[0];
    expect(system?.role).toBe('system');
    expect(system?.content).toContain('老婆对芒果过敏');
    expect(home.requests[0]?.authorization).toBe('Bearer fake-engine-key');
  });

  it('提醒增查改', async () => {
    const created = await t.app.inject({
      method: 'POST',
      url: '/api/v1/reminders',
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { title: '体检', due: '2030-05-01' },
    });
    expect(created.statusCode).toBe(201);
    const id = (created.json() as { id: string }).id;
    const patched = await t.app.inject({
      method: 'PATCH',
      url: `/api/v1/reminders/${id}`,
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { status: 'done' },
    });
    expect(patched.json()).toMatchObject({ status: 'done' });
  });

  it('请求参数校验', async () => {
    const res = await t.app.inject({
      method: 'POST',
      url: '/api/v1/reminders',
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { title: '', due: 'x', extra: 1 },
    });
    expect(res.statusCode).toBe(400);
    expect(res.json()).toMatchObject({ error: { code: 'invalid_request' } });
  });

  it('设置：切换默认引擎要求引擎存在', async () => {
    const bad = await t.app.inject({
      method: 'PUT',
      url: '/api/v1/settings',
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { defaultEngine: 'nope' },
    });
    expect(bad.statusCode).toBe(400);
    const ok = await t.app.inject({
      method: 'PUT',
      url: '/api/v1/settings',
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { localOnly: true },
    });
    expect(ok.json()).toMatchObject({ localOnly: true });
    // 仅本地模式下，通用问题也不走云端
    cloud.requests.length = 0;
    await chat(t.engineToken, { messages: [{ role: 'user', content: '讲个笑话' }] });
    expect(cloud.requests).toHaveLength(0);
    await t.app.inject({
      method: 'PUT',
      url: '/api/v1/settings',
      headers: { ...auth(), 'content-type': 'application/json' },
      payload: { localOnly: false },
    });
  });

  it('审计查询可按信任区过滤出网记录', async () => {
    const res = await t.app.inject({
      method: 'GET',
      url: '/api/v1/audit?zone=cloud',
      headers: auth(),
    });
    const entries = (res.json() as { entries: Array<{ zone: string; sensitivity: string }> })
      .entries;
    expect(entries.length).toBeGreaterThan(0);
    expect(entries.every((e) => e.zone === 'cloud' && e.sensitivity === 'public')).toBe(true);
  });
});
