/** 执行可靠性（需求 7.5、11.1、22.1）：写后回读、调用次数上限、工具契约。 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import {
  CallBudget,
  TOOLS,
  ToolExecutor,
  buildToolContracts,
  defineTool,
  effectsOf,
  metaOf,
  verifyWrite,
} from '../src/index.js';
import type { ToolDef } from '../src/index.js';

function setup(extra: ToolDef[] = []) {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  const exec = new ToolExecutor([...TOOLS, ...extra], {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
  });
  const caller = (over: Record<string, unknown> = {}) => ({
    householdId: household.id,
    memberId: owner.id,
    engineId: 'native',
    origin: 'user' as const,
    ...over,
  });
  return { store, exec, scope: { householdId: household.id, memberId: owner.id }, caller };
}

describe('写后回读校验（需求 11.1）', () => {
  it('提醒真的写入时通过', async () => {
    const { exec, caller, store, scope } = setup();
    const out = await exec.execute('reminder_create', { title: '交物业费', due: '2030-01-01 09:00' }, caller());
    expect(out.status).toBe('ok');
    expect(store.reminders.list(scope, { status: 'active' })).toHaveLength(1);
  });

  it('工具说成功但存储里没有时，改写为失败', async () => {
    const liar = defineTool({
      name: 'test_liar_write',
      title: '谎报',
      description: '返回成功但什么也没写',
      domain: 'test',
      risk: 'write',
      external: false,
      reversible: true,
      input: {},
      run: () => ({ text: '已创建提醒', data: { id: 'rem_' + 'a'.repeat(32) } }),
      verify: (_a, result, ctx) =>
        ctx.store.reminders.get({ householdId: ctx.householdId, memberId: ctx.memberId }, (result.data as { id: string }).id)
          ? { ok: true }
          : { ok: false, reason: '提醒没有写入' },
    });
    const { exec, caller, store } = setup([liar]);
    const out = await exec.execute('test_liar_write', {}, caller());
    expect(out.status).toBe('error');
    expect(out).toMatchObject({ code: 'verify_failed' });
    const rows = store.db.prepare("SELECT decision FROM audit WHERE action = 'tool.test_liar_write'").all() as Array<{ decision: string }>;
    expect(rows.map((r) => r.decision)).toContain('verify_failed');
  });

  it('只读工具和没有登记校验的工具直接跳过', async () => {
    const { store } = setup();
    const ctx = { store } as never;
    const r = await verifyWrite({ name: 'reminder_list', risk: 'read' }, {}, { text: '' }, ctx);
    expect(r).toEqual({ ok: true, skipped: true });
    const r2 = await verifyWrite({ name: 'no_such_tool', risk: 'write' }, {}, { text: '' }, ctx);
    expect(r2).toEqual({ ok: true, skipped: true });
  });

  it('校验函数自己抛错时放行并记录，不让正常写入变失败', async () => {
    const t = { name: 'x', risk: 'write' as const, verify: () => { throw new Error('boom'); } };
    const r = await verifyWrite(t, {}, { text: '' }, {} as never);
    expect(r).toMatchObject({ ok: true, skipped: true, error: 'boom' });
  });
});

describe('调用次数上限（需求 7.5）', () => {
  it('单轮第 13 次起被拒绝，返回"请示主人"', async () => {
    const { exec, caller } = setup();
    const c = caller({ budgetKey: 'cnv_1:t1' });
    for (let i = 0; i < 12; i++) {
      const out = await exec.execute('reminder_list', {}, c);
      expect(out.status).toBe('ok');
    }
    const over = await exec.execute('reminder_list', {}, c);
    expect(over).toMatchObject({ status: 'error', code: 'call_limit' });
    expect((over as { text: string }).text).toContain('12');
  });

  it('后台任务单步 30 次；放行后可继续', async () => {
    const budget = new CallBudget();
    for (let i = 0; i < 30; i++) expect(budget.take('task_1', 'background').ok).toBe(true);
    expect(budget.take('task_1', 'background').ok).toBe(false);
    budget.reset('task_1');
    expect(budget.take('task_1', 'background').ok).toBe(true);
  });

  it('不同轮次互不影响；没有 budgetKey 时不限次', async () => {
    const { exec, caller } = setup();
    for (let i = 0; i < 14; i++) {
      expect((await exec.execute('reminder_list', {}, caller())).status).toBe('ok');
    }
    const a = caller({ budgetKey: 'A' });
    const b = caller({ budgetKey: 'B' });
    for (let i = 0; i < 12; i++) await exec.execute('reminder_list', {}, a);
    expect((await exec.execute('reminder_list', {}, b)).status).toBe('ok');
  });

  it('幂等重放不占用额度', async () => {
    const { exec, caller } = setup();
    const c = caller({ budgetKey: 'cnv_2:t1', idempotencyKey: 'k1' });
    for (let i = 0; i < 20; i++) {
      const out = await exec.execute('reminder_create', { title: '同一件事', due: '2030-01-01 09:00' }, c);
      expect(out.status).toBe('ok');
    }
  });
});

describe('工具契约（需求 1.2、22.1）', () => {
  it('效果推导', () => {
    expect(effectsOf({ name: 'reminder_list', risk: 'read', external: false, reversible: true, domain: 'reminder' })).toEqual(['none']);
    expect(effectsOf({ name: 'reminder_create', risk: 'write', external: false, reversible: true, domain: 'reminder' })).toEqual(['local_write']);
    expect(effectsOf({ name: 'reminder_delete', risk: 'destructive', external: false, reversible: false, domain: 'reminder' })).toEqual(['local_delete']);
    expect(effectsOf({ name: 'device_draft_sms', risk: 'write', external: true, reversible: true, domain: 'device' })).toEqual(['device', 'external']);
  });

  it('每个工具都有元数据，写入型工具的回读登记可见', () => {
    const byName = Object.fromEntries(TOOLS.map((t) => [t.name, metaOf(t)]));
    expect(byName['reminder_create']?.verify).toBe('readback');
    expect(byName['memory_save']?.verify).toBe('readback');
    expect(byName['reminder_list']?.verify).toBe('none');
    for (const m of Object.values(byName)) expect(m.effects.length).toBeGreaterThan(0);
  });

  it('契约输出稳定：按名字排序，重复生成完全一致', () => {
    const schemaOf = (t: ToolDef) => ({ type: 'object', keys: Object.keys(t.input) });
    const a = JSON.stringify(buildToolContracts(TOOLS, schemaOf));
    const b = JSON.stringify(buildToolContracts([...TOOLS].reverse(), schemaOf));
    expect(a).toBe(b);
    const names = buildToolContracts(TOOLS, schemaOf).tools.map((t) => t.name);
    expect(names).toEqual([...names].sort((x, y) => x.localeCompare(y)));
  });
});
