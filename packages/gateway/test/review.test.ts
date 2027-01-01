import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import { DailyReview, reviewPrompt } from '../src/review.js';

/* docs/GAP_ANALYSIS.md 3.2：每日复盘（写完未运行，按项目约定在下次验证时执行） */

function setup(enabled = true) {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  let now = new Date('2026-09-29T21:35:00+08:00');
  const review = new DailyReview(
    { store, now: () => now },
    { enabled, hour: 21, minute: 30, timezone: 'Asia/Shanghai', engineId: () => 'dsh' },
  );
  return { store, scope, review, setNow: (d: string) => (now = new Date(d)) };
}

describe('每日复盘', () => {
  it('到点后为每位成员排一个 review 任务，一天只排一次', () => {
    const { store, scope, review } = setup();
    expect(review.tick([scope])).toBe(1);
    expect(review.tick([scope])).toBe(0);
    const [task] = store.tasks.list(scope);
    expect(task).toMatchObject({
      kind: 'review',
      engineId: 'dsh',
      status: 'queued',
      title: '今天的复盘',
    });
    expect(task?.prompt).toContain('butler_briefing');
  });

  it('未到点、超过两小时、未开启时不排', () => {
    const early = setup();
    early.setNow('2026-09-29T21:00:00+08:00');
    expect(early.review.tick([early.scope])).toBe(0);
    const late = setup();
    late.setNow('2026-09-29T23:40:00+08:00');
    expect(late.review.tick([late.scope])).toBe(0);
    const off = setup(false);
    expect(off.review.tick([off.scope])).toBe(0);
  });

  it('提示里带上当天管家做过的事', () => {
    expect(reviewPrompt('记了 3 笔账')).toContain('今天管家记了 3 笔账');
    expect(reviewPrompt(undefined)).not.toContain('参考');
  });
});
