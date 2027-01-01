import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { mcpCall, startFakeUpstream, startHearth, toolText } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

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
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  url: string,
  payload?: unknown,
) =>
  t.app.inject({
    method,
    url,
    headers: {
      authorization: `Bearer ${t.deviceToken}`,
      ...(payload ? { 'content-type': 'application/json' } : {}),
    },
    payload: payload as Record<string, unknown> | undefined,
  });

const nowIso = () => new Date().toISOString();

describe('管家接口', () => {
  it('上报信号 → 生成事务并关联目标；重复上报幂等；验证码丢弃', async () => {
    const body = {
      signals: [
        {
          sourceId: 'sms-1',
          source: 'sms',
          text: '【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件',
          receivedAt: nowIso(),
        },
        {
          sourceId: 'sms-2',
          source: 'sms',
          text: '【淘宝】验证码 482913，请勿泄露',
          receivedAt: nowIso(),
        },
      ],
    };
    const first = await call('POST', '/api/v1/signals', body);
    expect(first.json()).toMatchObject({ accepted: 1, dropped: 1 });
    const again = await call('POST', '/api/v1/signals', body);
    expect(again.json()).toMatchObject({ accepted: 0, duplicates: 1 });

    const matters = (await call('GET', '/api/v1/matters')).json() as {
      matters: Array<{ kind: string; goals: string[] }>;
    };
    expect(matters.matters).toHaveLength(1);
    expect(matters.matters[0]?.goals).toContain('time.nothing_forgotten');
  });

  it('简报：包含事务与可执行动作、重点目标', async () => {
    const b = (await call('GET', '/api/v1/briefing')).json() as {
      headline: string;
      items: Array<{ kind: string; actions: Array<{ type: string }> }>;
      focusGoals: Array<{ id: string }>;
    };
    expect(b.items[0]?.kind).toBe('parcel');
    expect(b.focusGoals.map((g) => g.id)).toContain('money.bills');
  });

  it('到家时提前取快递提醒；反馈“别再提醒”', async () => {
    // 兜底时间是当天 18:30，晚于该时刻运行时已无可提前的推送；固定到未来以免依赖运行时刻
    const future = new Date(Date.now() + 3_600_000).toISOString();
    t.rt.store.db
      .prepare(
        "UPDATE nudge SET not_before = ? WHERE category = 'parcel.pickup' AND status = 'pending'",
      )
      .run(future);
    const r = (await call('PUT', '/api/v1/presence', { atHome: true })).json() as {
      advanced: number;
    };
    expect(r.advanced).toBe(1);
    const nudge = t.rt.store.db
      .prepare("SELECT id FROM nudge WHERE category = 'parcel.pickup'")
      .get() as { id: string };
    expect(
      (await call('POST', `/api/v1/nudges/${nudge.id}/feedback`, { verdict: 'mute' })).statusCode,
    ).toBe(200);
    const scope = { householdId: t.householdId, memberId: t.ownerId };
    expect(t.rt.store.feedback.mutedCategories(scope)).toContain('parcel.pickup');
  });

  it('事务标记完成后取消推送', async () => {
    const { matters } = (await call('GET', '/api/v1/matters')).json() as {
      matters: Array<{ id: string }>;
    };
    const id = matters[0]?.id ?? '';
    expect((await call('PATCH', `/api/v1/matters/${id}`, { status: 'done' })).json()).toMatchObject(
      { status: 'done' },
    );
    expect(
      ((await call('GET', '/api/v1/matters')).json() as { matters: unknown[] }).matters,
    ).toHaveLength(0);
  });

  it('记账汇总', async () => {
    await call('POST', '/api/v1/signals', {
      signals: [
        {
          sourceId: 'sms-3',
          source: 'sms',
          text: '【工商银行】您尾号5678卡在美团外卖消费人民币45.80元',
          receivedAt: nowIso(),
        },
      ],
    });
    const s = (await call('GET', '/api/v1/finance/summary?days=7')).json() as {
      totalOut: number;
      byCategory: Array<{ category: string }>;
    };
    expect(s.totalOut).toBe(45.8);
    expect(s.byCategory[0]?.category).toBe('餐饮');
  });

  it('目标：查看；调整层级受能力与重点上限约束', async () => {
    const g = (await call('GET', '/api/v1/goals')).json() as {
      goals: Array<{ id: string; effectiveTier: string }>;
      maxFocus: number;
    };
    expect(g.goals.find((x) => x.id === 'kids.math')?.effectiveTier).toBe('dormant');

    // 缺能力的目标不能唤醒
    const wake = await call('PUT', '/api/v1/goals/kids.math/tier', { tier: 'focus' });
    expect(wake.statusCode).toBe(409);
    expect(wake.json()).toMatchObject({ error: { code: 'capability_missing' } });

    // 降级、恢复
    expect(
      (await call('PUT', '/api/v1/goals/money.anomaly/tier', { tier: 'watch' })).json(),
    ).toMatchObject({ effectiveTier: 'watch' });
    expect(
      (await call('PUT', '/api/v1/goals/money.anomaly/tier', { tier: null })).json(),
    ).toMatchObject({ effectiveTier: 'focus' });
  });

  it('能力评测达标后，休眠目标变为可唤醒并允许唤醒', async () => {
    t.rt.store.capabilityScores.record('ocr.handwriting', 0.9, 'test');
    t.rt.store.capabilityScores.record('reasoning.math_error_analysis', 0.9, 'test');
    const c = (await call('GET', '/api/v1/goals/capabilities')).json() as {
      wakeable: Array<{ id: string }>;
    };
    expect(c.wakeable.map((w) => w.id)).toContain('kids.math');
    // 重点目标已满 4/5，还有 1 个名额
    expect(
      (await call('PUT', '/api/v1/goals/kids.math/tier', { tier: 'focus' })).json(),
    ).toMatchObject({ effectiveTier: 'focus' });
    // 名额用完
    expect(
      (await call('PUT', '/api/v1/goals/health.checkups/tier', { tier: 'focus' })).json(),
    ).toMatchObject({ error: { code: 'focus_limit' } });
  });

  it('入职：家庭档案与按目标汇总的信息来源', async () => {
    await call('PUT', '/api/v1/profile', {
      facts: [{ category: '孩子', key: '年级', value: '五年级' }],
    });
    expect(
      ((await call('GET', '/api/v1/profile')).json() as { facts: unknown[] }).facts,
    ).toHaveLength(1);
    const o = (await call('GET', '/api/v1/onboarding')).json() as {
      step: string;
      sources: Array<{ id: string; goals: string[] }>;
    };
    expect(o.step).toBe('profile');
    expect(o.sources.find((s) => s.id === 'sms')?.goals.length).toBeGreaterThan(0);
    expect((await call('PUT', '/api/v1/onboarding', { step: 'done' })).json()).toMatchObject({
      step: 'done',
    });
  });

  it('对话时注入情境快照（含重点目标）', async () => {
    const c = (await call('POST', '/api/v1/conversations', {})).json() as { id: string };
    home.requests.length = 0;
    await call('POST', `/api/v1/conversations/${c.id}/messages`, { content: '这周要注意什么' });
    const system = (
      home.requests[0]?.body['messages'] as Array<{ role: string; content: string }>
    )[0];
    expect(system?.content).toContain('重点目标');
    expect(system?.content).toContain('不错过任何还款日');
  });
});

describe('管家升级（BUTLER_UPGRADE）', () => {
  it('随手交给管家：抽得出截止的存成账单，识别不了的变成待办，并写入管家日志', async () => {
    const r = await call('POST', '/api/v1/capture', {
      text: '各位家长：本周五前请在小程序缴纳研学费 380 元',
      source: 'share',
    });
    // 「研学费」命中缴费规则：落库是 bill + 硬截止，回话里的 kind 必须和库里一样
    expect(r.json()).toMatchObject({
      kind: 'bill',
      matter: { title: expect.stringContaining('学校费用') },
    });

    const loose = await call('POST', '/api/v1/capture', {
      text: '阳台的灯好像忘关了，回去看一眼',
      source: 'share',
    });
    expect(loose.json()).toMatchObject({
      kind: 'todo',
      matter: { title: expect.stringContaining('阳台的灯') },
    });

    const j = (await call('GET', '/api/v1/journal?days=1')).json() as {
      entries: Array<{ kind: string }>;
    };
    expect(j.entries.map((e) => e.kind)).toContain('capture');
  });

  it('稍后提醒：推送改回待投放并推迟', async () => {
    await call('POST', '/api/v1/signals', {
      signals: [
        {
          sourceId: 'sms-big',
          source: 'sms',
          text: '【招商银行】您尾号1234的信用卡在苹果商店消费人民币3,000.00元',
          receivedAt: nowIso(),
        },
      ],
    });
    const n = t.rt.store.db
      .prepare("SELECT id FROM nudge WHERE category = 'payment.large'")
      .get() as { id: string };
    const r = await call('POST', `/api/v1/nudges/${n.id}/snooze`, { until: '1h' });
    expect(r.statusCode).toBe(200);
    expect(new Date((r.json() as { notBefore: string }).notBefore).getTime()).toBeGreaterThan(
      Date.now() + 50 * 60_000,
    );
    expect(
      (await call('POST', '/api/v1/nudges/ndg_missing/snooze', { until: '1h' })).statusCode,
    ).toBe(404);
  });

  it('MCP 管家工具：智能体建事务、查账、看简报', async () => {
    const list = await mcpCall(t, 'tools/list', {});
    const names = (list.json?.['result'] as { tools: Array<{ name: string }> }).tools.map(
      (x) => x.name,
    );
    expect(names).toEqual(
      expect.arrayContaining(['butler_briefing', 'matter_create', 'finance_query', 'goal_log']),
    );

    const created = await mcpCall(t, 'tools/call', {
      name: 'matter_create',
      // 简报只展示 14 天内到期的事
      arguments: {
        title: '交物业费',
        due: new Date(Date.now() + 3 * 86_400_000).toISOString().slice(0, 10),
      },
    });
    expect(toolText(created.json)).toContain('已交给管家跟进');
    const matters = t.rt.store.matters.list(
      { householdId: t.householdId, memberId: t.ownerId },
      { kind: 'todo' },
    );
    expect(matters.find((m) => m.title === '交物业费')?.dueAt).toBeTruthy();

    const fin = await mcpCall(t, 'tools/call', { name: 'finance_query', arguments: { days: 7 } });
    expect(toolText(fin.json)).toContain('最近 7 天');

    const brief = await mcpCall(t, 'tools/call', { name: 'butler_briefing', arguments: {} });
    expect(toolText(brief.json)).toContain('交物业费');

    const log = await mcpCall(t, 'tools/call', {
      name: 'goal_log',
      arguments: { goal: 'money.tracking', note: '本月外卖控制在 600 元以内' },
    });
    expect(toolText(log.json)).toContain('已记录');
  });
});
