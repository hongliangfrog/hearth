import { beforeEach, describe, expect, it } from 'vitest';
import { DEFAULT_DEVICE_CLOUD_BUDGET_TOKENS, createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';

/*
 * 手机离线待同步队列（docs/shengji/UPGRADE_REQUIREMENTS.md D-6）：
 * 按 client_op_id 幂等；回放失败整体回滚；增量同步按 updated_at 取变化。
 */

let store: Store;
let scope: Scope;

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  scope = { householdId: household.id, memberId: owner.id };
});

describe('SyncOpRepo 回放', () => {
  it('同一 client_op_id 只执行一次，重放返回首次结果', () => {
    let runs = 0;
    const first = store.syncOps.replay(
      scope,
      { clientOpId: 'op-1111', kind: 'reminder', payload: {} },
      () => {
        runs++;
        return { reminderId: 'rem_1' };
      },
    );
    expect(first).toEqual({ replayed: false, result: { reminderId: 'rem_1' } });
    const second = store.syncOps.replay(
      scope,
      { clientOpId: 'op-1111', kind: 'reminder', payload: {} },
      () => {
        runs++;
        return { reminderId: 'rem_2' };
      },
    );
    expect(second).toEqual({ replayed: true, result: { reminderId: 'rem_1' } });
    expect(runs).toBe(1);
  });

  it('执行失败不登记：修正后可以重试', () => {
    const r1 = (() => {
      try {
        store.syncOps.replay(scope, { clientOpId: 'op-2222', kind: 'capture', payload: {} }, () => {
          throw new Error('boom');
        });
      } catch {
        return 'threw';
      }
    })();
    expect(r1).toBe('threw');
    // 没有留下“已登记”的记录
    expect(store.syncOps.list(scope)).toHaveLength(0);
    const r2 = store.syncOps.replay(
      scope,
      { clientOpId: 'op-2222', kind: 'capture', payload: {} },
      () => 'ok',
    );
    expect(r2).toEqual({ replayed: false, result: 'ok' });
  });

  it('list 返回已处理操作与结果（手机对账用）', () => {
    store.syncOps.replay(
      scope,
      { clientOpId: 'op-3333', kind: 'signals', payload: { n: 1 } },
      () => ({ accepted: 1 }),
    );
    const ops = store.syncOps.list(scope);
    expect(ops).toHaveLength(1);
    expect(ops[0]).toMatchObject({
      clientOpId: 'op-3333',
      kind: 'signals',
      result: { accepted: 1 },
    });
  });
});

describe('离线缓存增量', () => {
  it('matters.updatedSince / reminders.updatedSince 只回变化过的行', () => {
    store.matters.upsert(scope, { kind: 'todo', title: '旧事务', fields: {} });
    store.reminders.create(scope, {
      title: '旧提醒',
      dueAt: new Date('2026-10-01T02:00:00.000Z'),
      repeat: 'none',
    });
    // 把旧行的时间戳拨回过去（同毫秒创建会让“时间先后”不确定）
    store.db
      .prepare("UPDATE matter SET updated_at = '2026-09-01T00:00:00.000Z' WHERE title = '旧事务'")
      .run();
    store.db
      .prepare("UPDATE reminder SET updated_at = '2026-09-01T00:00:00.000Z' WHERE title = '旧提醒'")
      .run();

    const t0 = '2026-10-05T00:00:00.000Z';
    // 此后发生变化的数据
    store.matters.upsert(scope, { kind: 'todo', title: '新事务', fields: {} });
    store.reminders.create(scope, {
      title: '新提醒',
      dueAt: new Date('2026-10-06T02:00:00.000Z'),
      repeat: 'none',
    });
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '结案我', fields: {} });
    store.matters.setStatus(scope, matter.id, 'done');

    const matters = store.matters.updatedSince(scope, t0);
    expect(matters.map((m) => m.title)).toEqual(expect.arrayContaining(['新事务', '结案我']));
    expect(matters.some((m) => m.title === '旧事务')).toBe(false);

    const reminders = store.reminders.updatedSince(scope, t0);
    expect(reminders.map((r) => r.title)).toEqual(['新提醒']);
  });
});

describe('手机直连用量与预算（C-5）', () => {
  it('deviceTokensUsed 只合计设备上报的直连用量，按月计算', () => {
    const monthStart = new Date('2026-10-01T00:00:00.000Z');
    const base = {
      householdId: scope.householdId,
      memberId: scope.memberId,
      action: 'llm.request',
      decision: 'ok',
      zone: 'cloud',
    };
    store.audit.write({ ...base, actor: 'device:tok1', tokensIn: 1000, tokensOut: 500 });
    store.audit.write({ ...base, actor: 'device:tok1', tokensIn: 100, tokensOut: 50 });
    store.audit.write({ ...base, actor: 'device:tok2', tokensIn: 400, tokensOut: 0 });
    // 主机网关的调用（engine actor）不进直连预算
    store.audit.write({ ...base, actor: 'engine:butler', tokensIn: 9999, tokensOut: 9999 });
    // 上个月的直连不计入
    store.audit.write({ ...base, actor: 'device:tok1', tokensIn: 10000, tokensOut: 0 });
    store.db
      .prepare(
        "UPDATE audit SET ts = '2026-09-15T00:00:00.000Z' WHERE actor = 'device:tok1' AND tokens_in = 10000",
      )
      .run();

    expect(store.audit.deviceTokensUsed(scope.householdId, monthStart)).toBe(2050);
  });

  it('直连预算可设置、可清零上限，未设置时用默认值', () => {
    expect(store.settings.get(scope.householdId).deviceCloudBudgetTokens).toBeUndefined();
    // 读取方（settings 视图）在 undefined 时应回落到默认值
    expect(DEFAULT_DEVICE_CLOUD_BUDGET_TOKENS).toBe(20_000_000);
    store.settings.set(scope.householdId, { deviceCloudBudgetTokens: 100 });
    expect(store.settings.get(scope.householdId).deviceCloudBudgetTokens).toBe(100);
    store.settings.set(scope.householdId, { deviceCloudBudgetTokens: null });
    expect(store.settings.get(scope.householdId).deviceCloudBudgetTokens).toBeNull();
  });
});
