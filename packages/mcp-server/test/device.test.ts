import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import { z } from 'zod';
import {
  capabilityCatalog,
  deviceToolName,
  deviceTools,
  requiresDecisionMemo,
  schemaToShape,
} from '../src/index.js';
import type { ToolContext } from '../src/index.js';

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  store.deviceManifests.put(scope, 'tok_1', [
    {
      id: 'calendar',
      kind: 'both',
      title: '手机日历',
      description: '查看和添加日程',
      permitted: true,
      actions: [
        {
          name: 'add_event',
          description: '添加一条日程',
          risk: 'write',
          params: {
            type: 'object',
            properties: {
              title: { type: 'string' },
              start: { type: 'string' },
              minutes: { type: 'integer' },
            },
            required: ['title', 'start'],
          },
        },
      ],
    },
    {
      id: 'usage',
      kind: 'sense',
      title: '使用情况',
      description: 'App 使用时长',
      permitted: false,
      actions: [],
    },
  ]);
  const ctx = (): ToolContext => ({
    householdId: scope.householdId,
    memberId: scope.memberId,
    engineId: null,
    origin: 'user',
    timezone: 'Asia/Shanghai',
    store,
    logger: createLogger({ level: 'silent' }),
    now: () => new Date(),
  });
  return { store, scope, ctx };
}

describe('能力目录与授权', () => {
  it('手机上报、未授权的能力为 available；系统权限没给的为 needs_permission', () => {
    const { store, scope } = setup();
    const cat = capabilityCatalog(store, scope);
    expect(cat.find((c) => c.id === 'calendar')?.state).toBe('available');
    expect(cat.find((c) => c.id === 'usage')?.state).toBe('needs_permission');
    expect(cat.find((c) => c.id === 'email')?.state).toBe('coming_soon');
  });

  it('授权后才生成工具，收回后工具消失', () => {
    const { store, scope } = setup();
    expect(deviceTools(scope, { store })).toHaveLength(0);
    store.grants.set(scope, 'calendar', true);
    const tools = deviceTools(scope, { store });
    expect(tools.map((t) => t.name)).toEqual(['device_calendar_add_event']);
    store.grants.set(scope, 'calendar', false);
    expect(deviceTools(scope, { store })).toHaveLength(0);
  });

  it('执行：入队 → 手机回传 → 返回结果', async () => {
    const { store, scope, ctx } = setup();
    store.grants.set(scope, 'calendar', true);
    const tool = deviceTools(scope, { store, pollMs: 5, waitMs: 2000 })[0]!;
    const running = tool.run({ title: '家长会', start: '2026-10-08 19:00' }, ctx());
    // 模拟手机：领取并回传
    await new Promise((r) => setTimeout(r, 20));
    const [cmd] = store.deviceCommands.claim(scope);
    expect(cmd).toMatchObject({
      capability: 'calendar',
      action: 'add_event',
      args: { title: '家长会' },
    });
    store.deviceCommands.complete(scope, cmd!.id, {
      ok: true,
      text: '已添加：10月8日 19:00 家长会',
    });
    await expect(running).resolves.toMatchObject({ text: '已添加：10月8日 19:00 家长会' });
  });

  it('手机没回应时如实告诉管家，不报错', async () => {
    const { store, scope, ctx } = setup();
    store.grants.set(scope, 'calendar', true);
    const tool = deviceTools(scope, { store, pollMs: 5, waitMs: 30 })[0]!;
    const r = await tool.run({ title: 'x', start: '2026-10-08 19:00' }, ctx());
    expect(r.text).toContain('稍后');
  });
});

describe('JSON Schema → zod', () => {
  it('必填、可选、枚举', () => {
    const shape = schemaToShape({
      type: 'object',
      properties: {
        a: { type: 'string' },
        b: { type: 'integer' },
        c: { type: 'string', enum: ['x', 'y'] },
      },
      required: ['a'],
    });
    const s = z.object(shape).strict();
    expect(s.safeParse({ a: 'hi' }).success).toBe(true);
    expect(s.safeParse({ b: 1 }).success).toBe(false);
    expect(s.safeParse({ a: 'hi', c: 'z' }).success).toBe(false);
  });

  it('工具名只含安全字符', () => {
    expect(deviceToolName('notes', 'append-note')).toBe('device_notes_append_note');
  });
});

/**
 * R05 W9：需求 10.1 固定的那批手机工具。
 * 手机上报能力清单 → 服务端按清单生成工具，所以这里只核对“名字 + 风险声明”两件事：
 * 风险声明错了，授权、决策说明、可撤销提示都会跟着错。
 */
describe('R05 W9 手机工具的风险声明', () => {
  const W9 = [
    { id: 'alarm', title: '闹钟', kind: 'tool' as const, actions: [{ name: 'set', description: '设一个系统闹钟', risk: 'write' as const }] },
    { id: 'calendar', title: '手机日历', kind: 'tool' as const, actions: [{ name: 'write', description: '写一条日程（写后回读）', risk: 'write' as const }] },
    { id: 'notify', title: '本机通知', kind: 'tool' as const, actions: [{ name: 'show', description: '弹一条通知', risk: 'write' as const }] },
    { id: 'open', title: '打开缴费页', kind: 'tool' as const, actions: [{ name: 'link', description: '打开白名单内的缴费页', risk: 'external' as const }] },
    { id: 'draft', title: '起草与打开', kind: 'tool' as const, actions: [{ name: 'sms', description: '把短信填好但不发送', risk: 'external' as const }] },
    { id: 'contacts', title: '通讯录', kind: 'tool' as const, actions: [{ name: 'lookup', description: '只回姓名和后 4 位', risk: 'read' as const }] },
    { id: 'location', title: '位置', kind: 'tool' as const, actions: [{ name: 'category', description: '只回家/公司/外出', risk: 'read' as const }] },
  ];

  function setupW9() {
    const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: 'Asia/Shanghai',
      ownerName: 'o',
    });
    const scope = { householdId: household.id, memberId: owner.id };
    store.deviceManifests.put(
      scope,
      'tok_w9',
      W9.map((c) => ({
        id: c.id,
        kind: c.kind,
        title: c.title,
        description: c.title,
        permitted: true,
        actions: c.actions.map((a) => ({
          name: a.name,
          description: a.description,
          risk: a.risk,
          params: { type: 'object', properties: {}, required: [] },
        })),
      })),
    );
    for (const c of W9) store.grants.set(scope, c.id, true);
    return { store, scope };
  }

  it('七个能力都变成工具，名字与需求 10.1 一致', () => {
    const { store, scope } = setupW9();
    const names = deviceTools(scope, { store })
      .map((t) => t.name)
      .sort();
    expect(names).toEqual([
      'device_alarm_set',
      'device_calendar_write',
      'device_contacts_lookup',
      'device_draft_sms',
      'device_location_category',
      'device_notify_show',
      'device_open_link',
    ]);
  });

  it('read 不动东西、external 不可撤销、write 可撤销', () => {
    const { store, scope } = setupW9();
    const by = new Map(deviceTools(scope, { store }).map((t) => [t.name, t]));
    for (const name of ['device_contacts_lookup', 'device_location_category']) {
      expect(by.get(name)!.risk).toBe('read');
      expect(by.get(name)!.external).toBe(false);
    }
    for (const name of ['device_alarm_set', 'device_calendar_write', 'device_notify_show']) {
      expect(by.get(name)!.risk).toBe('write');
      expect(by.get(name)!.external).toBe(false);
      expect(by.get(name)!.reversible).toBe(true);
    }
    for (const name of ['device_open_link', 'device_draft_sms']) {
      expect(by.get(name)!.risk).toBe('write');
      expect(by.get(name)!.external).toBe(true);
      expect(by.get(name)!.reversible).toBe(false);
    }
  });

  it('只有对外动作（打开页面、起草发送）需要先写决策说明', () => {
    const { store, scope } = setupW9();
    const memo = new Map(deviceTools(scope, { store }).map((t) => [t.name, requiresDecisionMemo(t)]));
    // 需求 27.2：代主人做一件会走出去的事，要先写下为什么这么做
    expect(memo.get('device_open_link')).toBe(true);
    expect(memo.get('device_draft_sms')).toBe(true);
    // 设闹钟、写日历、弹通知、查联系人、问在哪：都是本机或只读，不需要
    expect(memo.get('device_alarm_set')).toBe(false);
    expect(memo.get('device_calendar_write')).toBe(false);
    expect(memo.get('device_notify_show')).toBe(false);
    expect(memo.get('device_contacts_lookup')).toBe(false);
    expect(memo.get('device_location_category')).toBe(false);
  });

  it('收回授权后工具立刻消失（主人可以随时停掉任何一双手）', () => {
    const { store, scope } = setupW9();
    expect(deviceTools(scope, { store })).toHaveLength(W9.length);
    store.grants.set(scope, 'open', false);
    store.grants.set(scope, 'draft', false);
    const names = deviceTools(scope, { store }).map((t) => t.name);
    expect(names).not.toContain('device_open_link');
    expect(names).not.toContain('device_draft_sms');
    expect(names).toContain('device_alarm_set');
  });

  it('手机侧系统权限没到位时不生成工具', () => {
    const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
    const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
    const scope = { householdId: household.id, memberId: owner.id };
    store.deviceManifests.put(scope, 'tok_x', [
      {
        id: 'contacts',
        kind: 'tool',
        title: '通讯录',
        description: '查联系人',
        permitted: false,
        actions: [{ name: 'lookup', description: '查', risk: 'read' as const, params: { type: 'object', properties: {}, required: [] } }],
      },
    ]);
    store.grants.set(scope, 'contacts', true);
    expect(capabilityCatalog(store, scope).find((c) => c.id === 'contacts')?.state).toBe('needs_permission');
    expect(deviceTools(scope, { store })).toHaveLength(0);
  });
});
