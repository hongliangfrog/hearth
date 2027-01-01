import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import { TOOLS, describeForecast, personaLine, readPersona } from '../src/index.js';
import type { ToolContext } from '../src/index.js';

function setup(now = new Date('2026-09-30T02:00:00Z')) {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const ctx: ToolContext = {
    householdId: household.id,
    memberId: owner.id,
    engineId: 'butler',
    origin: 'user',
    timezone: 'Asia/Shanghai',
    store,
    logger: createLogger({ level: 'silent' }),
    now: () => now,
  };
  const tool = (name: string) => TOOLS.find((t) => t.name === name)!;
  return { store, ctx, tool, scope: { householdId: household.id, memberId: owner.id } };
}

describe('定时任务（T1）', () => {
  it('创建、列出、取消', async () => {
    const { ctx, tool, store, scope } = setup();
    const r = await tool('routine_create').run(
      {
        title: '周五排下周',
        prompt: '列出下周的安排',
        first: '2026-10-02 20:00',
        repeat: 'weekly',
      },
      ctx,
    );
    expect(r.text).toContain('周五排下周');
    const [routine] = store.routines.list(scope);
    expect(routine).toMatchObject({ repeat: 'weekly', nextAt: '2026-10-02T12:00:00.000Z' });
    expect((await tool('routine_list').run({}, ctx)).text).toContain('周五排下周');
    await tool('routine_cancel').run({ id: routine!.id }, ctx);
    expect(store.routines.list(scope)).toHaveLength(0);
  });

  it('时间已过去时拒绝', async () => {
    const { ctx, tool, store, scope } = setup();
    const r = await tool('routine_create').run(
      { title: '过去', prompt: '做点什么', first: '2026-09-01 08:00' },
      ctx,
    );
    expect(r.text).toContain('已经过去');
    expect(store.routines.list(scope)).toHaveLength(0);
  });

  it('到点后推进到下一次；一次性的停用', () => {
    const { store, scope } = setup();
    const weekly = store.routines.create(scope, {
      title: 'a',
      prompt: 'x',
      repeat: 'weekly',
      nextAt: new Date('2026-09-30T01:00:00Z'),
    });
    const once = store.routines.create(scope, {
      title: 'b',
      prompt: 'y',
      repeat: 'none',
      nextAt: new Date('2026-09-30T01:00:00Z'),
    });
    const now = new Date('2026-09-30T02:00:00Z');
    expect(
      store.routines
        .due(now)
        .map((r) => r.id)
        .sort(),
    ).toEqual([weekly.id, once.id].sort());
    store.routines.advance(weekly.id, now, new Date('2026-10-07T01:00:00Z'));
    store.routines.advance(once.id, now, null);
    expect(store.routines.due(now)).toHaveLength(0);
    expect(store.routines.list(scope).map((r) => r.id)).toEqual([weekly.id]);
  });
});

describe('管家眼中的我（T2）', () => {
  it('更新、清空，并生成情境行', async () => {
    const { ctx, tool, store, scope } = setup();
    await tool('persona_update').run({ field: '作息', value: '工作日 7 点起，11 点半睡' }, ctx);
    await tool('persona_update').run({ field: '在操心的事', value: '孩子升学' }, ctx);
    expect(readPersona(store, scope.householdId, scope.memberId)).toEqual([
      { field: '作息', value: '工作日 7 点起，11 点半睡' },
      { field: '在操心的事', value: '孩子升学' },
    ]);
    expect(personaLine(store, scope.householdId, scope.memberId)).toContain('作息：工作日 7 点起');
    await tool('persona_update').run({ field: '作息', value: '' }, ctx);
    expect(readPersona(store, scope.householdId, scope.memberId).map((f) => f.field)).toEqual([
      '在操心的事',
    ]);
  });

  it('画像按成员隔离', async () => {
    const { ctx, tool, store, scope } = setup();
    await tool('persona_update').run({ field: '饮食口味', value: '不吃辣' }, ctx);
    const other = store.members.add(scope.householdId, { name: '老婆', role: 'adult' });
    expect(readPersona(store, scope.householdId, other.id)).toEqual([]);
  });
});

describe('天气（T3）', () => {
  it('没开启时拒绝', async () => {
    const { ctx, tool } = setup();
    await expect(tool('weather_query').run({ place: '杭州' }, ctx)).rejects.toThrow('天气');
  });

  it('预报写成中文', () => {
    const t = describeForecast('杭州', {
      time: ['2026-10-01', '2026-10-02'],
      weather_code: [61, 0],
      temperature_2m_max: [24.4, 27],
      temperature_2m_min: [18.2, 19],
      precipitation_probability_max: [80, null],
    });
    expect(t).toBe('杭州天气：\n- 10-01 小雨 18~24℃ 降水概率 80%\n- 10-02 晴 19~27℃');
  });
});

describe('对话搜索（T7）', () => {
  it('按内容命中并返回片段', () => {
    const { store, scope } = setup();
    const c = store.conversations.create(scope, 'butler');
    store.conversations.appendMessage(c.id, 'user', '下周三带妈妈去医院复查，记得带医保卡');
    store.conversations.create(scope, 'butler');
    const r = store.conversations.search(scope, '医保卡');
    expect(r).toHaveLength(1);
    expect(r[0]!.conversation.id).toBe(c.id);
    expect(r[0]!.snippet).toContain('医保卡');
  });
});
