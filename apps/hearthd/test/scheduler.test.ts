import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { ReminderScheduler } from '@hearth/gateway';
import type { Notification, Notifier } from '@hearth/notify';
import { createStore, openDatabase } from '@hearth/store';

function setup(sendOk = true) {
  const db = openDatabase(':memory:');
  const store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const sent: Notification[] = [];
  const notifier: Notifier = {
    send: (_m, n) => {
      sent.push(n);
      return Promise.resolve(sendOk);
    },
  };
  let now = new Date('2026-10-01T02:00:00Z');
  const scheduler = new ReminderScheduler({
    store,
    notifier,
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
    intervalMs: 1000,
    now: () => now,
  });
  const scope = { householdId: household.id, memberId: owner.id };
  return { store, scheduler, sent, scope, setNow: (d: Date) => (now = d) };
}

describe('ReminderScheduler', () => {
  it('到期推送一次，之后不再重复', async () => {
    const { store, scheduler, sent, scope } = setup();
    store.reminders.create(scope, {
      title: '交物业费',
      dueAt: new Date('2026-10-01T01:00:00Z'),
      repeat: 'none',
    });
    store.reminders.create(scope, {
      title: '未来的事',
      dueAt: new Date('2026-12-01T01:00:00Z'),
      repeat: 'none',
    });
    expect(await scheduler.tick()).toBe(1);
    expect(sent[0]?.title).toBe('提醒：交物业费');
    expect(sent[0]?.body).toContain('2026-10-01 09:00');
    expect(await scheduler.tick()).toBe(0);
  });

  it('推送失败下一轮重试', async () => {
    const { store, scheduler, scope } = setup(false);
    const r = store.reminders.create(scope, {
      title: 'x',
      dueAt: new Date('2026-10-01T01:00:00Z'),
      repeat: 'none',
    });
    expect(await scheduler.tick()).toBe(0);
    expect(store.reminders.get(scope, r.id)?.notifiedAt).toBeNull();
  });

  it('重复提醒推进到下一次', async () => {
    const { store, scheduler, scope, setNow } = setup();
    const r = store.reminders.create(scope, {
      title: '吃药',
      dueAt: new Date('2026-10-01T01:00:00Z'),
      repeat: 'daily',
    });
    await scheduler.tick();
    expect(store.reminders.get(scope, r.id)?.dueAt).toBe('2026-10-02T01:00:00.000Z');
    setNow(new Date('2026-10-02T01:00:30Z'));
    expect(await scheduler.tick()).toBe(1);
  });

  it('推送写审计', async () => {
    const { store, scheduler, scope } = setup();
    store.reminders.create(scope, {
      title: 'x',
      dueAt: new Date('2026-10-01T01:00:00Z'),
      repeat: 'none',
    });
    await scheduler.tick();
    expect(store.audit.list(scope.householdId, { action: 'reminder.notified' })).toHaveLength(1);
  });
});
