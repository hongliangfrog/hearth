/**
 * R06 M0 / A-P0-1：待确认去重（缺陷 2）。
 * 主人把同一件事说几遍，"待我处理"里就该只有一条；换件事（不同日期、不同提醒）才另开。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import { TOOLS, ToolExecutor } from '../src/index.js';
import { normTitle, pendingKey } from '../src/pending-key.js';

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  // 一律先请主人确认（宪章 suggest 档），这样每次写调用都走 pending.create
  const exec = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
    autonomy: () => 'suggest',
  });
  const caller = {
    householdId: household.id,
    memberId: owner.id,
    engineId: 'native',
    origin: 'user' as const,
  };
  const list = () => store.pending.listPending(household.id, owner.id);
  return { store, exec, caller, list };
}

describe('normTitle 归一化', () => {
  it('空格与全角标点不算区别', () => {
    expect(normTitle('给 妈妈打电话！')).toBe(normTitle('给妈妈打电话'));
    expect(normTitle('交物业费')).toBe(normTitle(' 交物业费 '));
  });
  it('全角字母数字转半角后统一小写', () => {
    expect(normTitle('ＭＴＡ账单')).toBe(normTitle('mta账单'));
  });
  it('反例：不同内容不会碰巧相同', () => {
    expect(normTitle('交物业费')).not.toBe(normTitle('交电费'));
  });
});

describe('pendingKey 语义键', () => {
  it('提醒 = 标题归一 + 本地日期', () => {
    expect(pendingKey('reminder_create', { title: '交物业费', due: '2026-10-15 09:00' }, 'Asia/Shanghai')).toBe(
      'rem:交物业费:2026-10-15',
    );
    expect(
      pendingKey('reminder_create', { title: '交 物业费！', due: '2026-10-15 20:00' }, 'Asia/Shanghai'),
    ).toBe('rem:交物业费:2026-10-15');
  });
  it('记忆 = 内容归一；事务 = 标题归一；改与删按键里的 ID', () => {
    expect(pendingKey('memory_save', { content: '女儿对花生过敏' }, 'Asia/Shanghai')).toBe(
      'mem:女儿对花生过敏',
    );
    expect(pendingKey('matter_create', { title: '交研学费' }, 'Asia/Shanghai')).toBe('mat:交研学费');
    expect(pendingKey('reminder_update', { id: 'rem_abc' }, 'Asia/Shanghai')).toBe('remu:rem_abc');
    expect(pendingKey('memory_replace', { id: 'mem_abc' }, 'Asia/Shanghai')).toBe('memr:mem_abc');
  });
  it('不做去重的工具返回 undefined（不能误伤）', () => {
    expect(pendingKey('routine_create', { title: '周五排下周' }, 'Asia/Shanghai')).toBeUndefined();
    expect(pendingKey('notify_owner', { text: '告诉主人' }, 'Asia/Shanghai')).toBeUndefined();
    // 缺字段的也不去重，交给参数校验报错
    expect(pendingKey('reminder_create', { title: '   ' }, 'Asia/Shanghai')).toBeUndefined();
  });
});

describe('执行器待确认去重（缺陷 2）', () => {
  it('同一提醒连调 3 次 → 只有 1 条待确认，且 ID 不变', async () => {
    const { exec, caller, list } = setup();
    const args = { title: '交物业费', due: '2026-10-15 09:00' };
    const a = await exec.execute('reminder_create', args, caller);
    const b = await exec.execute('reminder_create', { title: '交 物业费！', due: '2026-10-15 18:00' }, caller);
    const c = await exec.execute('reminder_create', args, caller);
    expect(a.status).toBe('pending_confirmation');
    if (a.status !== 'pending_confirmation') return;
    expect(b.status).toBe('pending_confirmation');
    expect(c.status).toBe('pending_confirmation');
    if (b.status === 'pending_confirmation' && c.status === 'pending_confirmation') {
      expect(b.pending.id).toBe(a.pending.id);
      expect(c.pending.id).toBe(a.pending.id);
    }
    expect(list()).toHaveLength(1);
  });

  it('同一条重复时，后一次的参数会覆盖到那条上（不是保留最早的说法）', async () => {
    const { exec, caller, list } = setup();
    await exec.execute('reminder_create', { title: '交物业费', due: '2026-10-15 09:00' }, caller);
    await exec.execute(
      'reminder_create',
      { title: '交物业费', due: '2026-10-15 09:00', note: '带门禁卡' },
      caller,
    );
    const all = list();
    expect(all).toHaveLength(1);
    expect(all[0]!.preview).toContain('带门禁卡');
    expect(JSON.stringify(all[0]!.args)).toContain('带门禁卡');
    expect(all[0]!.dedupeKey).toBe('rem:交物业费:2026-10-15');
  });

  it('换个日期就是另一件事 → 2 条', async () => {
    const { exec, caller, list } = setup();
    await exec.execute('reminder_create', { title: '交物业费', due: '2026-10-15 09:00' }, caller);
    await exec.execute('reminder_create', { title: '交物业费', due: '2026-11-15 09:00' }, caller);
    expect(list()).toHaveLength(2);
  });

  it('换个标题 → 2 条', async () => {
    const { exec, caller, list } = setup();
    await exec.execute('reminder_create', { title: '交物业费', due: '2026-10-15 09:00' }, caller);
    await exec.execute('reminder_create', { title: '给妈妈打电话', due: '2026-10-15 09:00' }, caller);
    expect(list()).toHaveLength(2);
  });

  it('reminder_update 按 ID 去重：同一条提醒连改两次只堆积一条', async () => {
    const { exec, caller, list } = setup();
    const id = `rem_${'a'.repeat(32)}`;
    await exec.execute('reminder_update', { id, due: '2026-10-17 09:00' }, caller);
    await exec.execute('reminder_update', { id, due: '2026-10-18 09:00' }, caller);
    const all = list();
    expect(all).toHaveLength(1);
    expect(all[0]!.dedupeKey).toBe(`remu:${id}`);
  });

  it('不做去重的工具照旧各建一条（证明没有过度合并）', async () => {
    const { exec, caller, list } = setup();
    const base = { title: '周五排下周', prompt: '列出下周安排', first: '2026-10-16 20:00' };
    await exec.execute('routine_create', base, caller);
    await exec.execute('routine_create', base, caller);
    await exec.execute('routine_create', base, caller);
    expect(list()).toHaveLength(3);
  });

  it('反例：主人已经批准过的那条不再被复用', async () => {
    const { exec, caller, store, list } = setup();
    const args = { title: '交物业费', due: '2026-10-15 09:00' };
    const first = await exec.execute('reminder_create', args, caller);
    if (first.status !== 'pending_confirmation') throw new Error('测试前提不成立');
    expect(store.pending.claim(caller.householdId, first.pending.id, 'approved')).toBe(true);
    const second = await exec.execute('reminder_create', args, caller);
    expect(second.status).toBe('pending_confirmation');
    if (second.status === 'pending_confirmation') expect(second.pending.id).not.toBe(first.pending.id);
    expect(list()).toHaveLength(1);
  });
});
