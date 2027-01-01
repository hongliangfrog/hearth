/**
 * R05 数据层（迁移 v17–v20）的读写行为（W2）：执行权租约、提醒触发记录、模型用量月报、剧本运行与草稿。
 * 这里只验数据层语义，业务判断在各自的包里。
 */
import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';

const SECRET = 'test-secret-test-secret-test-secret-00';
const MIN = 60_000;
const T0 = '2026-10-06T00:00:00.000Z';

function freshStore(): { store: Store; scope: Scope } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  return { store, scope: { householdId: household.id, memberId: owner.id } };
}

const time = (iso: string) => new Date(iso);

describe('LeaseRepo.acquire：一项后台任务只在一处执行（需求 17.5）', () => {
  it('第一次能拿到，自己续约始终成功', () => {
    const { store } = freshStore();
    expect(store.leases.acquire('steward', 'nA', MIN, time(T0))).toBe(true);
    expect(store.leases.get('steward')).toEqual({ holder: 'nA', expiresAt: '2026-10-06T00:01:00.000Z' });
    expect(store.leases.acquire('steward', 'nA', MIN, time(T0))).toBe(true);
    expect(store.leases.acquire('steward', 'nA', MIN, time('2026-10-06T00:00:30.000Z'))).toBe(true);
    expect(store.leases.get('steward')?.holder).toBe('nA');
  });

  it('别人持有且没过期 → 拒绝，并且不改动现有记录', () => {
    const { store } = freshStore();
    store.leases.acquire('steward', 'nA', MIN, time(T0));
    expect(store.leases.acquire('steward', 'nB', MIN, time('2026-10-06T00:00:30.000Z'))).toBe(false);
    expect(store.leases.get('steward')).toEqual({ holder: 'nA', expiresAt: '2026-10-06T00:01:00.000Z' });
  });

  it('到点即可接管（expires_at <= now），没到点不行', () => {
    const { store } = freshStore();
    store.leases.acquire('steward', 'nA', MIN, time(T0));
    expect(store.leases.acquire('steward', 'nB', MIN, time('2026-10-06T00:00:59.000Z'))).toBe(false);
    expect(store.leases.acquire('steward', 'nB', MIN, time('2026-10-06T00:01:00.000Z'))).toBe(true);
    expect(store.leases.get('steward')).toEqual({ holder: 'nB', expiresAt: '2026-10-06T00:02:00.000Z' });
  });

  it('release 只认持有者：别人释放无效', () => {
    const { store } = freshStore();
    store.leases.acquire('steward', 'nA', MIN, time(T0));
    store.leases.release('steward', 'nB');
    expect(store.leases.get('steward')?.holder).toBe('nA');
    store.leases.release('steward', 'nA');
    expect(store.leases.get('steward')).toBeUndefined();
  });

  it('三项各自独立，互不抢占', () => {
    const { store } = freshStore();
    expect(store.leases.acquire('deadline', 'nA', MIN, time(T0))).toBe(true);
    expect(store.leases.acquire('rhythm', 'nB', MIN, time(T0))).toBe(true);
    expect(store.leases.get('deadline')?.holder).toBe('nA');
    expect(store.leases.get('rhythm')?.holder).toBe('nB');
    expect(store.leases.get('steward')).toBeUndefined();
  });
});

describe('ReminderFireRepo：同一键只记第一次（需求 15.4 双保险去重）', () => {
  it('第二次记录返回 false，表里仍只有一条', () => {
    const { store, scope } = freshStore();
    const key = 'rem:rem_1:1767225600000';
    expect(store.reminderFires.record(scope, key, '2026-10-08T00:00:00.000Z', 'mirror')).toBe(true);
    expect(store.reminderFires.record(scope, key, '2026-10-08T00:00:00.000Z', 'server')).toBe(false);
    expect(store.reminderFires.has(key)).toBe(true);
    const rows = store.reminderFires.recentFires(scope);
    expect(rows).toHaveLength(1);
    // 首次是谁记的就记谁（后到的来源不会改写）
    expect(rows[0]).toMatchObject({ key, source: 'mirror', dueAt: '2026-10-08T00:00:00.000Z' });
  });

  it('重复提醒的每次到点是不同键，各记一条', () => {
    const { store, scope } = freshStore();
    store.reminderFires.record(scope, 'rem:rem_1:1767225600000', '2026-01-01T00:00:00.000Z', 'mirror');
    store.reminderFires.record(scope, 'rem:rem_1:1767312000000', '2026-01-02T00:00:00.000Z', 'mirror');
    expect(store.reminderFires.recentFires(scope)).toHaveLength(2);
    expect(store.reminderFires.has('rem:rem_1:999')).toBe(false);
  });

  it('触发记录按成员隔离，不跨人可见', () => {
    const { store, scope } = freshStore();
    store.reminderFires.record(scope, 'rem:rem_1:1', '2026-10-08T00:00:00.000Z', 'server');
    const other: Scope = { householdId: scope.householdId, memberId: 'mem_other' };
    expect(store.reminderFires.recentFires(other)).toEqual([]);
  });

  it('recordMiss 可以重复记（漏发是事件流水，不去重）', () => {
    const { store, scope } = freshStore();
    store.reminderFires.recordMiss(scope, 'mat:mat_1:due', '2026-10-06T00:00:00.000Z');
    store.reminderFires.recordMiss(scope, 'mat:mat_1:due', '2026-10-06T00:00:00.000Z');
    expect(store.reminderFires.misses(scope)).toHaveLength(2);
    expect(store.reminderFires.misses(scope)[0]!.key).toBe('mat:mat_1:due');
    expect(store.reminderFires.misses({ householdId: scope.householdId, memberId: 'mem_other' })).toEqual([]);
  });
});

describe('ModelUsageRepo.month：按 UTC 月份分桶（需求 19.2）', () => {
  const usage = (
    store: Store,
    h: string,
    at: string,
    u: { tier: string; model: string; costCny: number; promptTokens?: number; outputTokens?: number },
  ) =>
    store.modelUsage.record(
      h,
      { tier: u.tier, model: u.model, costCny: u.costCny, promptTokens: u.promptTokens ?? 0, outputTokens: u.outputTokens ?? 0 },
      at,
    );

  it('上下月的行不混进来，档位与模型分别汇总', () => {
    const { store, scope } = freshStore();
    const h = scope.householdId;
    usage(store, h, '2026-09-30T23:59:59.000Z', { tier: 'fast', model: 'hearth-fast', costCny: 0.01 });
    usage(store, h, '2026-10-01T00:00:00.000Z', { tier: 'fast', model: 'hearth-fast', costCny: 0.02, promptTokens: 200, outputTokens: 40 });
    usage(store, h, '2026-10-15T08:00:00.000Z', { tier: 'think', model: 'hearth-think', costCny: 0.2, promptTokens: 500, outputTokens: 100 });
    usage(store, h, '2026-11-01T00:00:00.000Z', { tier: 'think', model: 'hearth-think', costCny: 0.5 });

    const oct = store.modelUsage.month(h, '2026-10');
    expect(oct.totalCny).toBeCloseTo(0.22, 10);
    expect(oct.promptTokens).toBe(700);
    expect(oct.outputTokens).toBe(140);
    expect(oct.byTier).toEqual([
      { tier: 'think', costCny: 0.2, calls: 1 },
      { tier: 'fast', costCny: 0.02, calls: 1 },
    ]);
    expect(oct.byModel).toEqual([
      { model: 'hearth-think', costCny: 0.2, calls: 1 },
      { model: 'hearth-fast', costCny: 0.02, calls: 1 },
    ]);
    expect(store.modelUsage.month(h, '2026-09').totalCny).toBeCloseTo(0.01, 10);
    expect(store.modelUsage.month(h, '2026-11').totalCny).toBeCloseTo(0.5, 10);
  });

  it('同档位多次调用合并成一条分组，calls 计数准确', () => {
    const { store, scope } = freshStore();
    const h = scope.householdId;
    usage(store, h, '2026-10-02T00:00:00.000Z', { tier: 'fast', model: 'hearth-fast', costCny: 0.1 });
    usage(store, h, '2026-10-03T00:00:00.000Z', { tier: 'fast', model: 'hearth-fast', costCny: 0.1 });
    const m = store.modelUsage.month(h, '2026-10');
    expect(m.byTier).toEqual([{ tier: 'fast', costCny: 0.2, calls: 2 }]);
    expect(m.byModel[0]!.calls).toBe(2);
  });

  it('空月份全 0，不报错', () => {
    const { store, scope } = freshStore();
    expect(store.modelUsage.month(scope.householdId, '2026-08')).toEqual({
      totalCny: 0,
      promptTokens: 0,
      outputTokens: 0,
      byTier: [],
      byModel: [],
    });
  });

  it('record 返回新行 id；成员缺省写 null（Hub 上后台任务没有明确成员）', () => {
    const { store, scope } = freshStore();
    const id = store.modelUsage.record(
      scope.householdId,
      { tier: 'embed', model: 'hearth-embed', promptTokens: 5, outputTokens: 0, costCny: 0 },
      '2026-10-04T00:00:00.000Z',
    );
    expect(id.startsWith('mu_')).toBe(true);
    const row = store.db.prepare<[string], { member_id: string | null; turn_id: string | null }>(
      'SELECT member_id, turn_id FROM model_usage WHERE id = ?',
    ).get(id);
    expect(row).toEqual({ member_id: null, turn_id: null });
  });
});

describe('PlaybookRepo：运行状态与同类草稿唯一（需求 8.3、8.5）', () => {
  it('同一 kind 只能有一份待批草稿；批过之后可以再提', () => {
    const { store, scope } = freshStore();
    const h = scope.householdId;
    const first = store.playbooks.proposeDraft(h, 'insurance_renewal', 'id: insurance_renewal\n');
    expect(first).toMatchObject({ kind: 'insurance_renewal', status: 'proposed', decisionId: null });
    // 唯一索引（household_id, kind）WHERE status='proposed'
    expect(store.playbooks.proposeDraft(h, 'insurance_renewal', '换个说法')).toBeUndefined();
    // 别的 kind 不受影响
    expect(store.playbooks.proposeDraft(h, 'parcel_pickup', 'id: parcel_pickup\n')).toBeDefined();
    expect(store.playbooks.drafts(h, 'proposed')).toHaveLength(2);

    store.playbooks.decideDraft(first!.id, 'approved', 'dec_1');
    expect(store.playbooks.draft(first!.id)).toMatchObject({ status: 'approved', decisionId: 'dec_1' });
    expect(store.playbooks.proposeDraft(h, 'insurance_renewal', '第二份')).toBeDefined();
    expect(store.playbooks.drafts(h)).toHaveLength(3);
    expect(store.playbooks.drafts(h, 'approved')).toHaveLength(1);
  });

  it('decideDraft 不传 decisionId 时保留原值', () => {
    const { store, scope } = freshStore();
    const d = store.playbooks.proposeDraft(scope.householdId, 'trip_plan', 'id: trip_plan\n')!;
    store.playbooks.decideDraft(d.id, 'rejected', 'dec_9');
    store.playbooks.decideDraft(d.id, 'rejected');
    expect(store.playbooks.draft(d.id)).toMatchObject({ status: 'rejected', decisionId: 'dec_9' });
    expect(store.playbooks.drafts(scope.householdId, 'proposed')).toEqual([]);
  });

  it('createRun 起点是 running / stepIndex 0；saveRun 之后读回新状态', () => {
    const { store, scope } = freshStore();
    const run = store.playbooks.createRun(scope, { playbookId: 'trip_plan', inputs: { days: 3 } });
    expect(run).toMatchObject({
      playbookId: 'trip_plan',
      status: 'running',
      stepIndex: 0,
      inputs: { days: 3 },
      asked: [],
      matterId: null,
    });
    expect(store.playbooks.getRun(run.id)).toEqual(run);
    expect(store.playbooks.activeRuns(scope).map((r) => r.id)).toEqual([run.id]);

    store.playbooks.saveRun({ ...run, status: 'waiting', stepIndex: 2, asked: ['目的地'], matterId: 'mat_1' });
    expect(store.playbooks.getRun(run.id)).toMatchObject({
      status: 'waiting',
      stepIndex: 2,
      asked: ['目的地'],
      matterId: 'mat_1',
    });
    expect(store.playbooks.runForMatter(scope, 'mat_1')?.id).toBe(run.id);
    expect(store.playbooks.runForMatter(scope, 'mat_other')).toBeUndefined();
  });

  it('跑完或取消的运行不再算"活跃"，也不再占用事务', () => {
    const { store, scope } = freshStore();
    const run = store.playbooks.createRun(scope, { playbookId: 'parcel_pickup', matterId: 'mat_2' });
    store.playbooks.saveRun({ ...run, status: 'done' });
    expect(store.playbooks.activeRuns(scope)).toEqual([]);
    expect(store.playbooks.runForMatter(scope, 'mat_2')).toBeUndefined();
    // 同一条事务可以再开一次运行
    expect(store.playbooks.createRun(scope, { playbookId: 'parcel_pickup', matterId: 'mat_2' }).id).not.toBe(run.id);
  });

  it('countMattersOfKind：同类事务出现次数（第 3 次才起草）', () => {
    const { store, scope } = freshStore();
    expect(store.playbooks.countMattersOfKind(scope, 'medicine_refill')).toBe(0);
    for (const [i, title] of ['买降压药', '再买降压药', '第三次买降压药'].entries()) {
      store.matters.upsert(scope, {
        kind: 'medicine_refill',
        title,
        fields: {},
        dedupeKey: `test:refill:${i}`,
      });
    }
    expect(store.playbooks.countMattersOfKind(scope, 'medicine_refill')).toBe(3);
    expect(store.playbooks.countMattersOfKind(scope, 'parcel_pickup')).toBe(0);
  });
});

describe('AutonomyRepo：档位与连续确认统计（需求 14.2、14.3）', () => {
  it('没设过档位时读回 undefined，统计读回全 0', () => {
    const { store, scope } = freshStore();
    expect(store.autonomy.level(scope, 'reminder')).toBeUndefined();
    expect(store.autonomy.levels(scope)).toEqual({});
    expect(store.autonomy.stat(scope, 'reminder')).toEqual({
      category: 'reminder',
      streak: 0,
      approvals: 0,
      undos: 0,
      proposedAt: null,
    });
  });

  it('setLevel 覆盖而不是新增，类别之间互不影响', () => {
    const { store, scope } = freshStore();
    store.autonomy.setLevel(scope, 'reminder', 3);
    store.autonomy.setLevel(scope, 'reminder', 4);
    store.autonomy.setLevel(scope, 'device', 1);
    expect(store.autonomy.levels(scope)).toEqual({ reminder: 4, device: 1 });
    expect(store.db.prepare<[], { n: number }>('SELECT COUNT(*) n FROM autonomy_level').get()!.n).toBe(2);
  });

  it('saveStat 写回后按类别读回（提议时间也要能存）', () => {
    const { store, scope } = freshStore();
    store.autonomy.saveStat(scope, { category: 'matter', streak: 10, approvals: 10, undos: 1, proposedAt: T0 });
    expect(store.autonomy.stat(scope, 'matter')).toEqual({
      category: 'matter',
      streak: 10,
      approvals: 10,
      undos: 1,
      proposedAt: T0,
    });
    // 别的类别不受影响
    expect(store.autonomy.stat(scope, 'reminder').streak).toBe(0);
  });
});
