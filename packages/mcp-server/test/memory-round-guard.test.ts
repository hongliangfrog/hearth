/**
 * R06 M0 / A-P0-2：记忆策略兜底（缺陷 6）。
 * 主人更正一条记忆时，管家应该只走 memory_replace；同一轮里不要再把被否定的旧说法另存一条。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import { TOOLS, ToolExecutor } from '../src/index.js';

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const exec = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  return { store, exec, scope };
}

const caller = (householdId: string, memberId: string, budgetKey: string) => ({
  householdId,
  memberId,
  engineId: 'native',
  origin: 'user' as const,
  budgetKey,
});

describe('同一轮里 replace 之后不再另存（缺陷 6）', () => {
  it('先更正、再想另存一条否定的旧说法：第二条不落库', async () => {
    const { store, exec, scope } = setup();
    // 先有一条记忆
    const first = await exec.execute(
      'memory_save',
      { content: '女儿对花生过敏' },
      caller(scope.householdId, scope.memberId, 'turn-1'),
    );
    expect(first.status).toBe('ok');

    const mem = store.memories.search(scope, '花生', 5)[0];
    if (!mem) throw new Error('测试前提不成立：没查到刚存的记忆');

    // 主人更正：memory_replace 一律先转待确认（本轮"已经处理过"它）
    const rep = await exec.execute(
      'memory_replace',
      { id: mem.id, content: '女儿对大豆过敏' },
      caller(scope.householdId, scope.memberId, 'turn-1'),
    );
    expect(rep.status).toBe('pending_confirmation');

    // 同一轮里模型又想把被否定的旧说法另存一条 —— 兜底拦住
    const again = await exec.execute(
      'memory_save',
      { content: '女儿不对花生过敏' },
      caller(scope.householdId, scope.memberId, 'turn-1'),
    );
    expect(again.status).toBe('ok');
    if (again.status === 'ok') expect(again.result.text).toContain('不再另存');
    expect(store.memories.search(scope, '花生', 10)).toHaveLength(1);
  });

  it('反例：换了新的一轮（不同 budgetKey）就正常保存，不误伤', async () => {
    const { store, exec, scope } = setup();
    await exec.execute(
      'memory_save',
      { content: '女儿对花生过敏' },
      caller(scope.householdId, scope.memberId, 'turn-a'),
    );
    const mem = store.memories.search(scope, '花生', 5)[0];
    if (!mem) throw new Error('测试前提不成立');
    await exec.execute(
      'memory_replace',
      { id: mem.id, content: '女儿对大豆过敏' },
      caller(scope.householdId, scope.memberId, 'turn-a'),
    );
    // 下一轮主人另外交代一条无关的记忆，必须正常入库
    const out = await exec.execute(
      'memory_save',
      { content: '老婆喜欢喝热豆浆' },
      caller(scope.householdId, scope.memberId, 'turn-b'),
    );
    expect(out.status).toBe('ok');
    if (out.status === 'ok') expect(out.result.text).not.toContain('不再另存');
    expect(store.memories.search(scope, '豆浆', 10).length).toBe(1);
  });

  it('反例：没有 budgetKey（CLI、测试直连）不做本轮判断', async () => {
    const { store, exec, scope } = setup();
    await exec.execute(
      'memory_save',
      { content: '儿子鞋码32' },
      caller(scope.householdId, scope.memberId, 'turn-c'),
    );
    const mem = store.memories.search(scope, '鞋码', 5)[0];
    if (!mem) throw new Error('测试前提不成立');
    await exec.execute(
      'memory_replace',
      { id: mem.id, content: '儿子鞋码33' },
      caller(scope.householdId, scope.memberId, 'turn-c'),
    );
    const out = await exec.execute('memory_save', { content: '家门口停车位编号B2' }, {
      householdId: scope.householdId,
      memberId: scope.memberId,
      engineId: null,
      origin: 'user' as const,
    });
    expect(out.status).toBe('ok');
    expect(store.memories.search(scope, '停车位', 10).length).toBe(1);
  });
});
