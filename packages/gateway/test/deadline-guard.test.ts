/** 截止兜底（docs/TAKEOVER.md B4）与一本账字段（迁移 v13）。 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import type { Notification, Notifier } from '@hearth/notify';
import { createStore, openDatabase } from '@hearth/store';
import { DeadlineGuard, currentStage, deadlineNotification } from '../src/deadline-guard.js';

const DAY = 86_400_000;

function setup(now: Date, okSend = true) {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  const sent: Array<{ memberId: string; n: Notification }> = [];
  const notifier: Notifier = {
    send: (memberId, n) => {
      if (okSend) sent.push({ memberId, n });
      return Promise.resolve(okSend);
    },
  };
  let clock = now;
  const guard = new DeadlineGuard({
    store,
    notifier,
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
    now: () => clock,
  });
  return { store, scope, sent, guard, setNow: (d: Date) => (clock = d) };
}

describe('currentStage', () => {
  const deadline = new Date('2026-10-20T00:00:00Z');
  it('7 天以外不提醒', () => {
    expect(currentStage(deadline, new Date(deadline.getTime() - 8 * DAY))).toBeUndefined();
  });
  it('取已到的最紧节点', () => {
    expect(currentStage(deadline, new Date(deadline.getTime() - 6 * DAY))).toBe('7d');
    expect(currentStage(deadline, new Date(deadline.getTime() - 2 * DAY))).toBe('3d');
    expect(currentStage(deadline, new Date(deadline.getTime() - 3_600_000))).toBe('1d');
    expect(currentStage(deadline, new Date(deadline.getTime() + 1))).toBe('due');
  });
});

describe('deadlineNotification', () => {
  it('说清谁在办、下一步', () => {
    const n = deadlineNotification(
      {
        id: 'm',
        title: '车险续保',
        assignee: 'steward',
        phase: 'waiting',
        nextAction: '催保险公司报价',
        waitingOn: '保险公司',
      },
      '3d',
      new Date('2026-10-20T00:00:00Z'),
      'Asia/Shanghai',
    );
    expect(n.title).toBe('还剩 3 天：车险续保');
    expect(n.body).toContain('等保险公司回复');
    expect(n.body).toContain('下一步：催保险公司报价');
    expect(n.priority).toBe(4);
    expect(n.ref).toEqual({ matterId: 'm' });
  });
  it('主人自己负责时如实说', () => {
    const n = deadlineNotification(
      {
        id: 'm',
        title: '交物业费',
        assignee: null,
        phase: 'active',
        nextAction: null,
        waitingOn: null,
      },
      'due',
      new Date('2026-10-20T00:00:00Z'),
      'Asia/Shanghai',
    );
    expect(n.title).toBe('已到截止：交物业费');
    expect(n.body).toContain('目前由你负责');
    expect(n.priority).toBe(5);
  });
});

describe('一本账字段', () => {
  it('新建事务默认 active、无负责人；patchLedger 只改传入的字段', () => {
    const { store, scope } = setup(new Date());
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '续车险', fields: {} });
    expect(matter.phase).toBe('active');
    expect(matter.assignee).toBeNull();
    const m2 = store.matters.patchLedger(scope, matter.id, {
      assignee: 'steward',
      phase: 'waiting',
      waitingOn: '保险公司',
    });
    expect(m2?.assignee).toBe('steward');
    expect(m2?.phase).toBe('waiting');
    expect(m2?.title).toBe('续车险');
    expect(store.matters.listByPhase(scope, 'waiting').map((m) => m.id)).toEqual([matter.id]);
    expect(() =>
      store.matters.patchLedger(scope, matter.id, { phase: 'bogus' as never }),
    ).toThrow();
  });

  it('合并信号只补空的账本字段，不覆盖已设定的截止', () => {
    const { store, scope } = setup(new Date());
    const first = store.matters.upsert(scope, {
      kind: 'bill',
      title: '信用卡账单',
      fields: {},
      dedupeKey: 'card:1',
      ledger: { deadlineAt: '2026-10-20T00:00:00Z' },
    });
    expect(first.matter.deadlineAt).toBe('2026-10-20T00:00:00Z');
    const again = store.matters.upsert(scope, {
      kind: 'bill',
      title: '信用卡账单',
      fields: {},
      dedupeKey: 'card:1',
      ledger: { deadlineAt: '2026-10-25T00:00:00Z', nextAction: '提醒还款' },
    });
    expect(again.matter.deadlineAt).toBe('2026-10-20T00:00:00Z');
    expect(again.matter.nextAction).toBe('提醒还款');
  });

  it('推进记录按时间正序', () => {
    const { store, scope } = setup(new Date());
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: 'x', fields: {} });
    store.matters.addEvent(scope, matter.id, {
      actor: 'steward',
      kind: 'handoff',
      summary: '接手',
    });
    store.matters.addEvent(scope, matter.id, {
      actor: 'steward',
      kind: 'step',
      summary: '起草询价',
    });
    expect(store.matters.events(scope, matter.id).map((e) => e.summary)).toEqual([
      '接手',
      '起草询价',
    ]);
  });
});

describe('DeadlineGuard', () => {
  it('每个节点只推一次，到下一个节点再推', async () => {
    const deadline = new Date('2026-10-20T00:00:00Z');
    const { store, scope, sent, guard, setNow } = setup(new Date(deadline.getTime() - 5 * DAY));
    store.matters.upsert(scope, {
      kind: 'bill',
      title: '交物业费',
      fields: {},
      ledger: { deadlineAt: deadline.toISOString() },
    });

    expect(await guard.tick()).toBe(1);
    expect(await guard.tick()).toBe(0);
    expect(sent[0]?.n.title).toBe('还剩 7 天：交物业费');
    expect(sent[0]?.memberId).toBe(scope.memberId);

    setNow(new Date(deadline.getTime() - 2 * DAY));
    expect(await guard.tick()).toBe(1);
    expect(sent[1]?.n.title).toBe('还剩 3 天：交物业费');
  });

  it('停机多天后只补最紧的一个节点', async () => {
    const deadline = new Date('2026-10-20T00:00:00Z');
    const { store, scope, sent, guard } = setup(new Date(deadline.getTime() - 3_600_000));
    store.matters.upsert(scope, {
      kind: 'bill',
      title: '交物业费',
      fields: {},
      ledger: { deadlineAt: deadline.toISOString() },
    });
    expect(await guard.tick()).toBe(1);
    expect(sent.map((s) => s.n.title)).toEqual(['还剩 1 天：交物业费']);
    // 更早的节点已一并标记，不会再补
    expect(await guard.tick()).toBe(0);
  });

  it('推送失败不记账，下一轮重试', async () => {
    const deadline = new Date('2026-10-20T00:00:00Z');
    const { store, scope, guard } = setup(new Date(deadline.getTime() - 2 * DAY), false);
    const { matter } = store.matters.upsert(scope, {
      kind: 'bill',
      title: 'x',
      fields: {},
      ledger: { deadlineAt: deadline.toISOString() },
    });
    expect(await guard.tick()).toBe(0);
    expect(store.matters.hasDeadlineAlert(matter.id, '3d')).toBe(false);
  });

  it('已结案的事务不提醒', async () => {
    const deadline = new Date('2026-10-20T00:00:00Z');
    const { store, scope, sent, guard } = setup(new Date(deadline.getTime() - 2 * DAY));
    const { matter } = store.matters.upsert(scope, {
      kind: 'bill',
      title: 'x',
      fields: {},
      ledger: { deadlineAt: deadline.toISOString() },
    });
    store.matters.setStatus(scope, matter.id, 'done');
    expect(await guard.tick()).toBe(0);
    expect(sent).toHaveLength(0);
  });
});
