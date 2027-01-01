import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import { TOOLS, ToolExecutor, conflictQuestion, extractFacts, judgeConflict } from '../src/index.js';

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  const exec = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  const caller = { householdId: household.id, memberId: owner.id, engineId: 'native', origin: 'user' as const };
  return { store, exec, scope, caller };
}

describe('事实抽取', () => {
  it('过敏、生日、鞋码、车牌', () => {
    expect(extractFacts('女儿对花生过敏')[0]).toMatchObject({ subject: '女儿', attribute: '过敏', value: '花生', profile: true });
    expect(extractFacts('老婆生日是3月8号')[0]).toMatchObject({ subject: '老婆', attribute: '生日' });
    expect(extractFacts('儿子的鞋码是32')[0]).toMatchObject({ subject: '儿子', attribute: '鞋码', value: '32', profile: false });
    expect(extractFacts('我的车牌是京A12345')[0]).toMatchObject({ attribute: '车牌', value: '京A12345' });
  });

  it('抽不出来就是空（不乱拦）', () => {
    expect(extractFacts('今天天气不错')).toEqual([]);
    expect(extractFacts('周五要开家长会')).toEqual([]);
  });
});

describe('冲突判断', () => {
  const fact = { subject: '儿子', attribute: '鞋码', value: '33' };
  it('值相同不重复写', () => {
    expect(judgeConflict(fact, [{ id: 'mem_1', value: '33' }], '儿子鞋码33')).toEqual({ kind: 'same', existingId: 'mem_1' });
  });
  it('值不同是冲突，并给出询问话术', () => {
    const v = judgeConflict(fact, [{ id: 'mem_1', value: '32' }], '儿子鞋码33');
    expect(v.kind).toBe('conflict');
    expect(conflictQuestion(fact, '32')).toContain('以哪个为准');
  });
  it('过敏可以并存多个，除非有替换语义', () => {
    const f = { subject: '女儿', attribute: '过敏', value: '芒果' };
    expect(judgeConflict(f, [{ id: 'm', value: '花生' }], '女儿对芒果过敏').kind).toBe('none');
    expect(judgeConflict(f, [{ id: 'm', value: '花生' }], '女儿不对花生过敏，其实是对芒果过敏').kind).toBe('conflict');
  });
});

describe('memory_save 冲突（需求 6.2、6.3）', () => {
  it('第一次写入正常；档案类事实同时写入家庭档案', async () => {
    const { exec, caller, store, scope } = setup();
    const out = await exec.execute('memory_save', { content: '女儿对花生过敏' }, caller);
    expect(out.status).toBe('ok');
    expect(store.memories.search(scope, '', 10)).toHaveLength(1);
    const profile = store.profile.all(scope.householdId);
    expect(profile.find((p) => p.key === '女儿.过敏')?.value).toBe('花生');
  });

  it('同一属性不同的值：不覆盖，生成一条待确认', async () => {
    const { exec, caller, store, scope } = setup();
    await exec.execute('memory_save', { content: '儿子的鞋码是32' }, caller);
    const out = await exec.execute('memory_save', { content: '儿子的鞋码是33' }, caller);
    expect(out.status).toBe('ok');
    expect(store.memories.search(scope, '鞋码', 10).map((m) => m.content)).toEqual(['儿子的鞋码是32']);
    const pending = store.pending.listPending(scope.householdId, scope.memberId);
    expect(pending).toHaveLength(1);
    expect(pending[0]!.tool).toBe('memory_replace');
    expect(pending[0]!.reason).toContain('以哪个为准');
  });

  it('主人确认后才覆盖，并更新家庭档案', async () => {
    const { exec, caller, store, scope } = setup();
    await exec.execute('memory_save', { content: '老婆生日是3月8号' }, caller);
    await exec.execute('memory_save', { content: '老婆生日是3月9号' }, caller);
    const p = store.pending.listPending(scope.householdId, scope.memberId)[0]!;
    const r = await exec.executeApproved(scope.householdId, p.id, scope.memberId);
    expect(r.status).toBe('ok');
    expect(store.memories.search(scope, '生日', 10).map((m) => m.content)).toEqual(['老婆生日是3月9号']);
    expect(store.profile.all(scope.householdId).find((x) => x.key === '老婆.生日')?.value).toBe('3月9号');
  });

  it('模型直接调用 memory_replace 需要确认，不会直接覆盖', async () => {
    const { exec, caller, store, scope } = setup();
    await exec.execute('memory_save', { content: '儿子的鞋码是32' }, caller);
    const mem = store.memories.search(scope, '鞋码', 1)[0]!;
    const out = await exec.execute('memory_replace', { id: mem.id, content: '儿子的鞋码是99' }, caller);
    expect(out.status).toBe('pending_confirmation');
    expect(store.memories.get(scope, mem.id)!.content).toBe('儿子的鞋码是32');
  });

  it('相同内容不重复', async () => {
    const { exec, caller, store, scope } = setup();
    await exec.execute('memory_save', { content: '儿子的鞋码是32' }, caller);
    await exec.execute('memory_save', { content: '儿子的鞋码是32' }, caller);
    expect(store.memories.search(scope, '', 10)).toHaveLength(1);
  });
});
