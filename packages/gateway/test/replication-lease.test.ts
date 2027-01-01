/**
 * 两核复制与执行权租约（需求 17.2、17.5、24）：
 *   - shouldExecuteHere 的全真值表（纯函数）；
 *   - syncOnce 用注入的假对端（fetchImpl）验证推、拉、游标前移、失败不前移；
 *   - mayExecute 的租约行为（Hub 直接执行，Edge 看对端心跳）。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, getCursor, openDatabase } from '@hearth/store';
import type { ReplOp, Store } from '@hearth/store';
import { ReplicationService, peerIsAlive, shouldExecuteHere } from '../src/replication.js';

const SECRET = 'test-secret-test-secret-test-secret-00';
const LEASE_MS = 60_000;

/* ------------------------------------------------------------------ 纯函数部分 */

const NOW = new Date('2026-10-06T00:00:00.000Z');
const at = (ms: number) => new Date(NOW.getTime() + ms).toISOString();

describe('peerIsAlive：超过租约时长算失联', () => {
  it('从没联系过就是失联', () => {
    expect(peerIsAlive(null, NOW.getTime(), LEASE_MS)).toBe(false);
  });
  it('租约期内在线；刚好等于租约时长算失联', () => {
    expect(peerIsAlive(NOW.getTime() - 30_000, NOW.getTime(), LEASE_MS)).toBe(true);
    expect(peerIsAlive(NOW.getTime() - LEASE_MS, NOW.getTime(), LEASE_MS)).toBe(false);
    expect(peerIsAlive(NOW.getTime() - LEASE_MS - 1, NOW.getTime(), LEASE_MS)).toBe(false);
  });
});

describe('shouldExecuteHere：租约三项的全真值表（需求 24）', () => {
  const self = { holder: 'nA', expiresAt: at(30_000) };
  const other = { holder: 'nB', expiresAt: at(30_000) };
  const expiredOther = { holder: 'nB', expiresAt: at(-1) };

  const cases: Array<[string, Parameters<typeof shouldExecuteHere>[0], boolean]> = [
    ['Hub，无租约', { role: 'hub', peerAlive: true, lease: undefined, nodeId: 'nA', now: NOW }, true],
    ['Hub，对端失联，无租约', { role: 'hub', peerAlive: false, lease: undefined, nodeId: 'nA', now: NOW }, true],
    ['Hub，自己持有', { role: 'hub', peerAlive: true, lease: self, nodeId: 'nA', now: NOW }, true],
    ['Hub，别人持有且未过期 → 不执行', { role: 'hub', peerAlive: false, lease: other, nodeId: 'nA', now: NOW }, false],
    ['Hub，别人持有但已过期 → 可以接管', { role: 'hub', peerAlive: true, lease: expiredOther, nodeId: 'nA', now: NOW }, true],
    ['Edge，Hub 在线 → 让位', { role: 'edge', peerAlive: true, lease: undefined, nodeId: 'nA', now: NOW }, false],
    ['Edge，Hub 在线，即使租约在自己手上也让位', { role: 'edge', peerAlive: true, lease: self, nodeId: 'nA', now: NOW }, false],
    ['Edge，Hub 失联，无租约 → 接管', { role: 'edge', peerAlive: false, lease: undefined, nodeId: 'nA', now: NOW }, true],
    ['Edge，Hub 失联，自己持有 → 继续', { role: 'edge', peerAlive: false, lease: self, nodeId: 'nA', now: NOW }, true],
    ['Edge，Hub 失联，但别人（别的 Edge）持有 → 不抢', { role: 'edge', peerAlive: false, lease: other, nodeId: 'nA', now: NOW }, false],
  ];
  for (const [label, input, want] of cases) {
    it(label, () => {
      expect(shouldExecuteHere(input)).toBe(want);
    });
  }

  it('同一行数据不能两处同时执行：给定同一份租约，两个节点的结论互补', () => {
    const lease = { holder: 'nB', expiresAt: at(30_000) };
    const a = shouldExecuteHere({ role: 'hub', peerAlive: false, lease, nodeId: 'nA', now: NOW });
    const b = shouldExecuteHere({ role: 'hub', peerAlive: false, lease, nodeId: 'nB', now: NOW });
    expect([a, b]).toEqual([false, true]);
  });
});

/* -------------------------------------------------------------------- 装配部分 */

interface Node {
  store: Store;
  scope: { householdId: string; memberId: string };
}

/** 建一个节点；shared 用来让两个节点认同一个家庭和成员（模拟同一户的两核）。
 *  节点 id 是 ReplicationService 自己生成的，测试不需要指定，所以不当参数传。*/
function makeNode(shared?: { householdId: string; memberId: string }): Node {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  if (shared) {
    store.db.pragma('foreign_keys = OFF');
    store.db.prepare('UPDATE household SET id = ? WHERE id = ?').run(shared.householdId, household.id);
    store.db.prepare('UPDATE member SET id = ?, household_id = ? WHERE id = ?').run(
      shared.memberId,
      shared.householdId,
      owner.id,
    );
    store.db.pragma('foreign_keys = ON');
  }
  const scope = shared
    ? { householdId: shared.householdId, memberId: shared.memberId }
    : { householdId: household.id, memberId: owner.id };
  return { store, scope };
}

const json = (payload: unknown) => ({ ok: true, status: 200, json: async () => payload }) as unknown as Response;

/** 假对端：把 /repl/push、/repl/pull 直接接到另一个节点的 ReplicationService 上。 */
function fakePeer(peer: () => ReplicationService, opts: { fail: boolean }): typeof fetch {
  return (async (input: string | URL | Request, init?: RequestInit) => {
    if (opts.fail) throw new Error('connection refused');
    const url = String(input);
    const p = peer();
    if (url.includes('/api/v1/repl/push')) {
      const body = JSON.parse(String(init?.body)) as { nodeId: string; ops: ReplOp[] };
      return json(p.receive(body.ops));
    }
    if (url.includes('/api/v1/repl/pull')) {
      const after = Number(/after=(\d+)/.exec(url)?.[1] ?? '0');
      return json(p.serve(after));
    }
    throw new Error(`假对端不认这个地址：${url}`);
  }) as unknown as typeof fetch;
}

interface ServiceOptions {
  role?: 'hub' | 'edge';
  /** 不给就没有对端地址（syncOnce 应当什么都不做） */
  fetchImpl?: typeof fetch;
  now?: () => Date;
}

function service(node: Node, nodeId: string, opts: ServiceOptions = {}): ReplicationService {
  return new ReplicationService({
    store: node.store,
    logger: createLogger({ level: 'silent' }),
    householdId: node.scope.householdId,
    role: opts.role ?? 'hub',
    peerUrl: opts.fetchImpl ? 'http://peer.example' : undefined,
    peerToken: 'irrelevant-in-tests',
    intervalMs: 1000,
    leaseMs: LEASE_MS,
    nodeId,
    fetchImpl: opts.fetchImpl,
    now: opts.now,
  });
}

const contents = (node: Node) => node.store.memories.search(node.scope, '', 20).map((m) => m.content);

describe('syncOnce：推、拉、游标前移（需求 17.1–17.3）', () => {
  it('本节点写的操作推给对方，对方的操作拉过来，游标随之前移', async () => {
    const a = makeNode();
    const b = makeNode(a.scope);
    const clock = new Date('2026-10-06T00:00:00.000Z');
    const now = () => clock;
    const opts = { fail: false };
    // B 只当被动端（不给自己配对端），A 的假对端指向 B；用函数取，避免互相引用
    const svcB = service(b, 'nB');
    const svcA = service(a, 'nA', { fetchImpl: fakePeer(() => svcB, opts), now });

    a.store.memories.save(a.scope, { content: '女儿对花生过敏' });
    a.store.reminders.create(a.scope, {
      title: '交物业费',
      dueAt: new Date('2026-10-09T01:00:00.000Z'),
      repeat: 'none',
    });
    b.store.memories.save(b.scope, { content: '周五家长会' });

    expect(getCursor(a.store.db, 'peer', 'push')).toBe(0);
    expect(getCursor(a.store.db, 'peer', 'pull')).toBe(0);

    await svcA.syncOnce();

    // 推：A 的两条到了 B
    expect(contents(b)).toContain('女儿对花生过敏');
    expect(b.store.reminders.list(b.scope).map((r) => r.title)).toContain('交物业费');
    // 拉：B 的一条到了 A
    expect(contents(a)).toContain('周五家长会');
    // 无回声：B 收到 A 的行，不会再替它们写自己的 oplog
    expect(svcB.serve(0).ops.map((o) => o.nodeId)).toEqual(['nB']);
    expect(getCursor(a.store.db, 'peer', 'push')).toBeGreaterThan(0);
    expect(getCursor(a.store.db, 'peer', 'pull')).toBeGreaterThan(0);
    const st = svcA.getStatus();
    expect(st.pushed).toBe(2);
    expect(st.pulled).toBe(1);
    expect(st.lastError).toBeNull();
    expect(st.peerReachable).toBe(true);
    expect(st.lastSyncAt).not.toBeNull();

    // 再同步一次：没有新操作，不会重复、游标不动
    const pushAt = getCursor(a.store.db, 'peer', 'push');
    await svcA.syncOnce();
    expect(getCursor(a.store.db, 'peer', 'push')).toBe(pushAt);
    expect(contents(a)).toHaveLength(2);
    expect(contents(b)).toHaveLength(2);
    expect(svcA.getStatus().pushed).toBe(2);
  });

  it('对端连不上：游标不前移、错误记进状态、下个间隔还能补', async () => {
    const a = makeNode();
    const b = makeNode(a.scope);
    const now = () => new Date('2026-10-06T00:00:00.000Z');
    const opts = { fail: false };
    const svcB = service(b, 'nB');
    const svcA = service(a, 'nA', { fetchImpl: fakePeer(() => svcB, opts), now });

    b.store.memories.save(b.scope, { content: '对方的第一条' });
    await svcA.syncOnce();
    expect(contents(a)).toContain('对方的第一条');
    const pullAt = getCursor(a.store.db, 'peer', 'pull');

    // B 又写了一条，但这次对端连不上
    b.store.memories.save(b.scope, { content: '对方的第二条' });
    opts.fail = true;
    await svcA.syncOnce();

    expect(getCursor(a.store.db, 'peer', 'pull')).toBe(pullAt);
    expect(contents(a)).not.toContain('对方的第二条');
    const st = svcA.getStatus();
    expect(st.peerReachable).toBe(false);
    expect(st.lastError).toContain('connection refused');

    // 对端恢复：一次同步就补齐（"恢复后 60 秒内"由 intervalSeconds ≤ 30 保证）
    opts.fail = false;
    await svcA.syncOnce();
    expect(contents(a)).toContain('对方的第二条');
    expect(getCursor(a.store.db, 'peer', 'pull')).toBeGreaterThan(pullAt);
    expect(svcA.getStatus().lastError).toBeNull();
  });

  it('没有配 peerUrl 时 syncOnce 什么都不做', async () => {
    const a = makeNode();
    const svc = service(a, 'nA');
    a.store.memories.save(a.scope, { content: '本地的一条' });
    await svc.syncOnce();
    expect(svc.getStatus().pushed).toBe(0);
    expect(svc.getStatus().peerReachable).toBeNull();
    expect(getCursor(a.store.db, 'peer', 'push')).toBe(0);
  });
});

describe('mayExecute：真的去抢租约（需求 17.5、24）', () => {
  it('Hub 直接执行并续上租约；三项各自独立', () => {
    const a = makeNode();
    const now = () => new Date('2026-10-06T00:00:00.000Z');
    const svc = service(a, 'nA', { now });
    expect(svc.mayExecute('steward')).toBe(true);
    expect(a.store.leases.get('steward')).toEqual({
      holder: 'nA',
      expiresAt: '2026-10-06T00:01:00.000Z',
    });
    expect(a.store.leases.get('deadline')).toBeUndefined();
    expect(a.store.leases.get('rhythm')).toBeUndefined();
    expect(svc.mayExecute('deadline')).toBe(true);
    // 已经是自己持有的，重复问同样是 true（续约）
    expect(svc.mayExecute('steward')).toBe(true);
  });

  it('Edge 在对端心跳有效期内让位，超时后接管', () => {
    const a = makeNode();
    let clock = new Date('2026-10-06T00:00:00.000Z');
    const svc = service(a, 'nA', { role: 'edge', now: () => clock });
    svc.receive([]); // 记一次对端心跳
    expect(svc.mayExecute('rhythm')).toBe(false);
    expect(a.store.leases.get('rhythm')).toBeUndefined();
    // 心跳超过租约时长 → 接管
    clock = new Date(clock.getTime() + LEASE_MS + 1);
    expect(svc.mayExecute('rhythm')).toBe(true);
    expect(a.store.leases.get('rhythm')?.holder).toBe('nA');
    expect(svc.getStatus().nodeId).toBe('nA');
  });

  it('noteRemoteLease 记下对端的租约后，本端不再抢同一项', () => {
    const a = makeNode();
    const clock = new Date('2026-10-06T00:00:00.000Z');
    const svc = service(a, 'nA', { now: () => clock });
    svc.noteRemoteLease('deadline', 'nB', new Date(clock.getTime() + LEASE_MS).toISOString());
    expect(svc.mayExecute('deadline')).toBe(false);
    expect(svc.mayExecute('steward')).toBe(true);
  });

  it('别人持有且未过期 → 不抢；一旦过期 → 可以接管', () => {
    const a = makeNode();
    const now = () => new Date('2026-10-06T00:00:00.000Z');
    const svc = service(a, 'nA', { now });
    expect(a.store.leases.acquire('rhythm', 'nB', LEASE_MS, now())).toBe(true);
    expect(svc.mayExecute('rhythm')).toBe(false);
    // 过期租约可接管（ttl 为负 = 立刻过期）
    expect(a.store.leases.acquire('rhythm', 'nB', -1000, now())).toBe(true);
    expect(svc.mayExecute('rhythm')).toBe(true);
    expect(a.store.leases.get('rhythm')?.holder).toBe('nA');
  });
});
