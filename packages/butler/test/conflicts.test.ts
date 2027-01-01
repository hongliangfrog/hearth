import { beforeEach, describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Store } from '@hearth/store';
import { ConflictWatcher } from '../src/index.js';

const TZ = 'Asia/Shanghai';
let store: Store;
let scope: { householdId: string; memberId: string };
const now = new Date('2026-09-28T02:00:00Z'); // 上海 周一 10:00

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: TZ, ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
});

describe('日程冲突', () => {
  it('日历与预约重叠时只提醒一次', () => {
    store.calendar.replaceWindow(scope, now, new Date(now.getTime() + 7 * 86_400_000), [
      {
        eventId: '1',
        title: '家长会',
        location: null,
        startAt: '2026-09-30T07:00:00Z',
        endAt: '2026-09-30T08:30:00Z',
        allDay: false,
      },
    ]);
    store.matters.upsert(scope, {
      kind: 'appointment',
      title: '预约 · 口腔医院',
      dueAt: '2026-09-30T07:30:00Z',
      fields: {},
      dedupeKey: 'appt:1',
    });
    const w = new ConflictWatcher({ store, now: () => now }, TZ);
    expect(w.scan(scope)).toBe(1);
    expect(w.scan(scope)).toBe(0);
  });

  it('没有重叠时不提醒', () => {
    store.calendar.replaceWindow(scope, now, new Date(now.getTime() + 7 * 86_400_000), [
      {
        eventId: '1',
        title: 'A',
        location: null,
        startAt: '2026-09-30T01:00:00Z',
        endAt: '2026-09-30T02:00:00Z',
        allDay: false,
      },
      {
        eventId: '2',
        title: 'B',
        location: null,
        startAt: '2026-09-30T02:00:00Z',
        endAt: '2026-09-30T03:00:00Z',
        allDay: false,
      },
    ]);
    expect(new ConflictWatcher({ store, now: () => now }, TZ).scan(scope)).toBe(0);
  });
});
