import { describe, expect, it } from 'vitest';
import { eventToBusy, findConflicts } from '../src/tools/calendar.js';

const h = (hh: number, mm = 0) => Date.UTC(2026, 9, 1, hh, mm);

describe('日历冲突', () => {
  it('重叠的日程两两列出，首尾相接不算冲突', () => {
    const c = findConflicts([
      { title: 'A', start: h(1), end: h(2), kind: 'event' },
      { title: 'B', start: h(1, 30), end: h(3), kind: 'event' },
      { title: 'C', start: h(3), end: h(4), kind: 'event' },
    ]);
    expect(c.map(([a, b]) => `${a.title}-${b.title}`)).toEqual(['A-B']);
  });

  it('日程与事务冲突，事务之间不算', () => {
    const c = findConflicts([
      { title: '看牙', start: h(1), end: h(3), kind: 'matter' },
      { title: '取快递', start: h(1), end: h(3), kind: 'matter' },
      { title: '家长会', start: h(2), end: h(4), kind: 'event' },
    ]);
    expect(c).toHaveLength(2);
    expect(c.every(([a, b]) => a.kind === 'event' || b.kind === 'event')).toBe(true);
  });

  it('全天日程不参与冲突判断', () => {
    expect(
      eventToBusy({
        eventId: '1',
        title: '国庆',
        location: null,
        startAt: '2026-10-01T00:00:00Z',
        endAt: '2026-10-02T00:00:00Z',
        allDay: true,
      }),
    ).toBeUndefined();
  });
});
