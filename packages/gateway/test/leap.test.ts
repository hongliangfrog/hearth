import { describe, expect, it } from 'vitest';
import { createStore, openDatabase, storeEvents } from '@hearth/store';
import type { StoreEvent } from '@hearth/store';
import { journalSource } from '../src/routes/butler.js';

/* docs/LEAP.md：实时通道事件（L3.1）、反馈闭环（L4.1、L4.2、L4.5）、日志来源（R2.3） */

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  return { store, scope: { householdId: household.id, memberId: owner.id } };
}

describe('实时通道事件（L3.1）', () => {
  it('写收件箱、待确认、设备指令时向该成员发事件，其他成员收不到', () => {
    const { store, scope } = setup();
    const got: StoreEvent['type'][] = [];
    const other: StoreEvent['type'][] = [];
    const off = storeEvents.subscribe(scope.householdId, scope.memberId, (e) => got.push(e.type));
    const off2 = storeEvents.subscribe(scope.householdId, 'someone-else', (e) =>
      other.push(e.type),
    );
    store.outbox.push(scope, { title: 't', body: 'b' });
    store.pending.create({
      ...scope,
      engineId: null,
      tool: 'x',
      args: {},
      preview: 'p',
      reason: 'r',
    });
    store.deviceCommands.enqueue(scope, { capability: 'alarm', action: 'set', args: {} });
    off();
    off2();
    store.outbox.push(scope, { title: 't2', body: 'b2' });
    expect(got).toEqual(['outbox', 'pending', 'command']);
    expect(other).toEqual([]);
  });
});

describe('反馈闭环（L4.1、L4.2）', () => {
  it('显式反馈互斥，重复点不重复计数', () => {
    const { store, scope } = setup();
    const e = store.journal.add(scope, { kind: 'matter.created', summary: '接下：交电费' });
    store.actionFeedback.add(scope, {
      targetType: 'journal',
      targetId: e.id,
      kind: e.kind,
      signal: 'useless',
    });
    store.actionFeedback.add(scope, {
      targetType: 'journal',
      targetId: e.id,
      kind: e.kind,
      signal: 'useless',
    });
    expect(store.actionFeedback.verdictOf(scope, 'journal', e.id)).toBe('useless');
    store.actionFeedback.add(scope, {
      targetType: 'journal',
      targetId: e.id,
      kind: e.kind,
      signal: 'useful',
    });
    expect(store.actionFeedback.verdictOf(scope, 'journal', e.id)).toBe('useful');
    const s = store.actionFeedback.summary(scope, new Date(Date.now() - 60_000));
    expect(s.byKind).toEqual([
      { kind: 'matter.created', useful: 1, useless: 0, never: 0, opened: 0, ignored: 0, undone: 0 },
    ]);
  });

  it('隐式与显式可以共存；批量查询回显', () => {
    const { store, scope } = setup();
    const a = store.journal.add(scope, { kind: 'insight', summary: 'a' });
    const b = store.journal.add(scope, { kind: 'insight', summary: 'b' });
    store.actionFeedback.add(scope, {
      targetType: 'journal',
      targetId: a.id,
      kind: 'insight',
      signal: 'undone',
    });
    store.actionFeedback.add(scope, {
      targetType: 'journal',
      targetId: a.id,
      kind: 'insight',
      signal: 'never',
      note: '别提醒小额扣款',
    });
    const v = store.actionFeedback.verdicts(scope, 'journal', [a.id, b.id]);
    expect(v.get(a.id)).toBe('never');
    expect(v.has(b.id)).toBe(false);
    const s = store.actionFeedback.summary(scope, new Date(Date.now() - 60_000));
    expect(s.byKind[0]).toMatchObject({ kind: 'insight', undone: 1, never: 1 });
    expect(s.notes[0]).toMatchObject({ signal: 'never', note: '别提醒小额扣款' });
  });

  it('推送忽略率：样本不足时不下结论', () => {
    const { store, scope } = setup();
    const since = new Date(Date.now() - 60_000);
    for (let i = 0; i < 3; i++)
      store.actionFeedback.add(scope, {
        targetType: 'outbox',
        targetId: `o${i}`,
        signal: 'ignored',
      });
    expect(store.actionFeedback.ignoreRate(scope, since)).toBeUndefined();
    for (let i = 3; i < 8; i++)
      store.actionFeedback.add(scope, {
        targetType: 'outbox',
        targetId: `o${i}`,
        signal: 'ignored',
      });
    store.actionFeedback.add(scope, { targetType: 'outbox', targetId: 'o9', signal: 'opened' });
    store.actionFeedback.add(scope, { targetType: 'outbox', targetId: 'o10', signal: 'opened' });
    expect(store.actionFeedback.ignoreRate(scope, since)).toBeCloseTo(0.8);
  });
});

describe('日志来源（R2.3）', () => {
  it('actor 映射为中文', () => {
    expect(journalSource('butler')).toBe('自动识别');
    expect(journalSource('system')).toBe('定时任务');
    expect(journalSource('member:mem_1')).toBe('你自己');
    expect(journalSource('engine:butler-think')).toBe('管家后台');
    expect(journalSource('engine:butler')).toBe('管家');
  });
});
