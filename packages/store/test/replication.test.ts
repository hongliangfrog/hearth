import { describe, expect, it } from 'vitest';
import {
  applyOps,
  createStore,
  enableReplication,
  openDatabase,
  readLocalOps,
} from '@hearth/store';
import type { ReplOp, Scope, Store } from '@hearth/store';

/*
 * Property 1：复制收敛。两个节点各自写入，操作以任意顺序、重复地交换后，两边的数据一致。
 * 不引入 fast-check：用带种子的伪随机打乱顺序，多轮覆盖。
 */

const SECRET = 'test-secret-test-secret-test-secret-00';

function makeNode(nodeId: string, shared?: { householdId: string; memberId: string }) {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  if (shared) {
    // 两端用同一个家庭 / 成员 ID：直接改写本节点的 ID
    store.db.pragma('foreign_keys = OFF');
    store.db.prepare('UPDATE household SET id = ? WHERE id = ?').run(shared.householdId, household.id);
    store.db.prepare('UPDATE member SET id = ?, household_id = ? WHERE id = ?').run(shared.memberId, shared.householdId, owner.id);
    store.db.pragma('foreign_keys = ON');
  }
  const scope: Scope = shared
    ? { householdId: shared.householdId, memberId: shared.memberId }
    : { householdId: household.id, memberId: owner.id };
  enableReplication(store.db, nodeId);
  return { store, scope };
}

function rng(seed: number) {
  let s = seed >>> 0;
  return () => {
    s = (s * 1664525 + 1013904223) >>> 0;
    return s / 0x1_0000_0000;
  };
}

function shuffle<T>(xs: readonly T[], rand: () => number): T[] {
  const a = [...xs];
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(rand() * (i + 1));
    [a[i], a[j]] = [a[j]!, a[i]!];
  }
  return a;
}

const snapshot = (store: Store) =>
  JSON.stringify({
    memory: store.db.prepare('SELECT id, content, tags, visibility FROM memory ORDER BY id').all(),
    reminder: store.db.prepare('SELECT id, title, due_at, status FROM reminder ORDER BY id').all(),
  });

describe('复制收敛', () => {
  // 12 个随机种子的性质测试：机器忙时（闸门并行跑多套测试）5 秒默认超时不够，给足 30 秒
  it('两端分别写入，乱序 + 重复交换后一致', () => {
    for (let seed = 1; seed <= 12; seed++) {
      const rand = rng(seed);
      const first = makeNode('nodeA');
      const b = makeNode('nodeB', first.scope);
      const a = first;

      a.store.memories.save(a.scope, { content: '女儿对花生过敏', tags: ['家人'] });
      a.store.reminders.create(a.scope, { title: '交物业费', dueAt: new Date('2026-10-09T01:00:00.000Z'), repeat: 'none' });
      b.store.memories.save(b.scope, { content: '周五家长会', tags: ['学校'] });
      b.store.reminders.create(b.scope, { title: '续保', dueAt: new Date('2026-10-20T01:00:00.000Z'), repeat: 'none' });

      const opsA = readLocalOps(a.store.db, 0).ops;
      const opsB = readLocalOps(b.store.db, 0).ops;
      const dup = (ops: ReplOp[]) => shuffle([...ops, ...ops.slice(0, Math.ceil(ops.length / 2))], rand);

      applyOps(b.store.db, dup(opsA), { householdId: a.scope.householdId });
      applyOps(a.store.db, dup(opsB), { householdId: a.scope.householdId });
      // 再来一遍，确认幂等
      applyOps(b.store.db, dup(opsA), { householdId: a.scope.householdId });

      expect(snapshot(a.store)).toBe(snapshot(b.store));
      expect(a.store.memories.search(a.scope, '', 10)).toHaveLength(2);
    }
  }, 30_000);

  it('同一条记忆两端都改，字段级后写者胜且两端一致', () => {
    const a = makeNode('nodeA');
    const b = makeNode('nodeB', a.scope);
    const m = a.store.memories.save(a.scope, { content: '原文', tags: ['x'] });
    applyOps(b.store.db, readLocalOps(a.store.db, 0).ops, { householdId: a.scope.householdId });

    a.store.memories.update(a.scope, m.id, { content: 'A 改的' });
    // B 的改动在 A 之后（HLC 更大）
    b.store.memories.update(b.scope, m.id, { tags: ['y'] });
    const opsA = readLocalOps(a.store.db, 0).ops;
    const opsB = readLocalOps(b.store.db, 0).ops;
    applyOps(a.store.db, opsB, { householdId: a.scope.householdId });
    applyOps(b.store.db, opsA, { householdId: a.scope.householdId });

    // 不同字段的改动都保留
    const ra = a.store.memories.get(a.scope, m.id)!;
    const rb = b.store.memories.get(b.scope, m.id)!;
    expect(ra.content).toBe('A 改的');
    expect(ra.tags).toEqual(['y']);
    expect(rb.content).toBe(ra.content);
    expect(rb.tags).toEqual(ra.tags);
  });

  it('删除用墓碑：旧的 upsert 乱序晚到不会让行复活', () => {
    const a = makeNode('nodeA');
    const b = makeNode('nodeB', a.scope);
    const m = a.store.memories.save(a.scope, { content: '会被删' });
    const created = readLocalOps(a.store.db, 0).ops;
    applyOps(b.store.db, created, { householdId: a.scope.householdId });

    expect(b.store.memories.delete(b.scope, m.id)).toBe(true);
    const all = readLocalOps(b.store.db, 0).ops;
    const del = all.filter((o) => o.kind === 'delete');
    expect(del).toHaveLength(1);

    applyOps(a.store.db, del, { householdId: a.scope.householdId });
    applyOps(a.store.db, created, { householdId: a.scope.householdId });
    expect(a.store.memories.get(a.scope, m.id)).toBeUndefined();
  });

  it('接收端拒绝别的家庭的行', () => {
    const a = makeNode('nodeA');
    const b = makeNode('nodeB');
    b.store.memories.save(b.scope, { content: '别人家的事' });
    const r = applyOps(a.store.db, readLocalOps(b.store.db, 0).ops, { householdId: a.scope.householdId });
    expect(r.rejected).toBeGreaterThan(0);
    expect(a.store.memories.search(a.scope, '', 10)).toHaveLength(0);
  });

  it('应用远端操作不会产生回声（本节点 oplog 不增加）', () => {
    const a = makeNode('nodeA');
    const b = makeNode('nodeB', a.scope);
    b.store.memories.save(b.scope, { content: '来自 B' });
    const before = readLocalOps(a.store.db, 0).ops.length;
    applyOps(a.store.db, readLocalOps(b.store.db, 0).ops, { householdId: a.scope.householdId });
    expect(readLocalOps(a.store.db, 0).ops.length).toBe(before);
  });
});
