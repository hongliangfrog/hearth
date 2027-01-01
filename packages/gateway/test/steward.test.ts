import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { ConversationService } from '../src/conversation.js';
import { Steward } from '../src/steward.js';

function setup(now: Date) {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  const steward = new Steward({
    store,
    conversations: {} as ConversationService,
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
    engineId: () => 'butler',
    goals: () => [
      {
        id: 'money.bills',
        title: '不错过任何还款日',
        tier: 'focus',
        does: ['到期前提醒'],
        autonomy: { reminder: 'auto' },
      },
      {
        id: 'kids.study',
        title: '孩子学习',
        tier: 'dormant',
        does: [],
        autonomy: {} as Record<string, string>,
      },
    ],
    capabilities: () => [
      {
        id: 'notes',
        title: '笔记',
        description: '读笔记',
        kind: 'both',
        origin: 'device',
        state: 'enabled',
        actions: [],
      },
      {
        id: 'usage',
        title: '使用情况',
        description: 'App 使用时长',
        kind: 'sense',
        origin: 'device',
        state: 'available',
        actions: [],
      },
    ],
    enabled: true,
    now: () => now,
  });
  return { store, scope, steward };
}

describe('管家工作循环：什么时候醒', () => {
  // 上海 2026-09-30 10:00
  const now = new Date('2026-09-30T02:00:00Z');

  it('当天还没醒过、已过每日例行时刻：醒', () => {
    const { steward, scope } = setup(now);
    expect(steward.triggerFor(scope, now, [])).toBe('每日例行');
  });

  it('自己约的时间到了：醒，并带上原因', () => {
    const { steward, scope } = setup(now);
    expect(steward.triggerFor(scope, now, ['看看快递取了没'])).toBe('自己约的：看看快递取了没');
  });

  it('例行已做过、没有新情况：不醒', () => {
    const { steward, scope, store } = setup(now);
    const id = store.steward.startRun(scope, '每日例行', 0);
    store.steward.finishRun(id, { status: 'idle', toolCalls: 0 });
    expect(steward.triggerFor(scope, now, [])).toBeUndefined();
  });

  it('新情况攒够一批：立即醒', () => {
    const { steward, scope, store } = setup(now);
    const id = store.steward.startRun(scope, '每日例行', 0);
    store.steward.finishRun(id, { status: 'idle', toolCalls: 0 });
    for (let i = 0; i < 8; i++)
      store.observations.add(scope, { source: 'notes', kind: 'note', body: `第 ${i} 条` });
    expect(steward.triggerFor(scope, now, [])).toBe('新情况 8 条');
  });

  it('达到每日上限：不醒', () => {
    const { steward, scope, store } = setup(now);
    for (let i = 0; i < 12; i++) store.steward.startRun(scope, 'x', 0);
    expect(steward.triggerFor(scope, now, ['约好的'])).toBeUndefined();
  });
});

describe('管家工作循环：看到什么', () => {
  const now = new Date('2026-09-30T02:00:00Z');

  it('简报包含目标（不含休眠的）、规矩、能力、新情况，并把外部内容标为资料', () => {
    const { steward, scope, store } = setup(now);
    store.steward.addNote(scope, '快递超过 2 天没取才提醒', 'owner');
    const o = store.observations.add(scope, {
      source: 'notes',
      kind: 'note',
      title: '待办',
      body: '下周三带妈妈去复查',
    })!;
    const text = steward.brief(scope, '新情况 1 条', [o]);
    expect(text).toContain('不错过任何还款日');
    expect(text).not.toContain('孩子学习');
    expect(text).toContain('【主人要求】：快递超过 2 天没取才提醒');
    expect(text).toContain('usage「使用情况」主人还没开');
    expect(text).toContain('<资料>');
    expect(text).toContain('下周三带妈妈去复查');
    expect(text.startsWith('[hearth:private]')).toBe(true);
  });

  it('交给管家的清单：突出负责人、下一步与硬截止', () => {
    const { steward, scope, store } = setup(now);
    const { matter } = store.matters.upsert(scope, {
      kind: 'todo',
      title: '车险续保',
      detail: '对比原保单',
      fields: {},
      ledger: {
        assignee: 'steward',
        nextAction: '整理去年保单',
        deadlineAt: '2026-10-20T12:00:00.000Z',
      },
    });
    const text = steward.brief(scope, '每日例行', []);
    expect(text).toContain('## 交给你的事');
    expect(text).toContain(matter.id);
    expect(text).toContain('车险续保 —— 对比原保单');
    expect(text).toContain('下一步：整理去年保单');
    expect(text).toContain('硬截止：10-20');
    expect(text).toContain('matter_decide');
  });
});

describe('管家认领交给自己的事务（docs/TAKEOVER.md B3）', () => {
  const now = new Date('2026-09-30T02:00:00Z'); // 上海 10:00

  it('交给管家的下一步到点：醒，原因带事务名', () => {
    const { steward, scope, store } = setup(now);
    const id = store.steward.startRun(scope, '每日例行', 0);
    store.steward.finishRun(id, { status: 'idle', toolCalls: 0 });
    // 把上次运行时间钉在每日例行（23:30Z）之后、nextAt（09-30T01:00Z）之前
    store.db.prepare("UPDATE steward_run SET started_at = '2026-09-29T23:45:00.000Z'").run();
    store.matters.upsert(scope, {
      kind: 'todo',
      title: '车险续保',
      fields: {},
      ledger: { assignee: 'steward', nextAction: '整理保单', nextAt: '2026-09-30T01:00:00.000Z' },
    });
    const trigger = steward.triggerFor(scope, now, []);
    expect(trigger).toContain('交给你的事到点了');
    expect(trigger).toContain('车险续保');
  });

  it('下一步还没到点：不因这件事醒', () => {
    const { steward, scope, store } = setup(now);
    const id = store.steward.startRun(scope, '每日例行', 0);
    store.steward.finishRun(id, { status: 'idle', toolCalls: 0 });
    store.matters.upsert(scope, {
      kind: 'todo',
      title: 'x',
      fields: {},
      ledger: { assignee: 'steward', nextAt: '2026-10-01T01:00:00.000Z' },
    });
    expect(steward.triggerFor(scope, now, [])).toBeUndefined();
  });

  it('到点醒过一次后不再重复醒（上次醒来晚于到点时刻）', () => {
    const { steward, scope, store } = setup(now);
    // 上次工作循环发生在 nextAt（09-29 01:00Z）之后、且晚于每日例行时刻（23:30Z）
    store.steward.startRun(scope, '每日例行', 0);
    store.db.prepare("UPDATE steward_run SET started_at = '2026-09-30T00:00:00.000Z'").run();
    store.matters.upsert(scope, {
      kind: 'todo',
      title: 'x',
      fields: {},
      ledger: { assignee: 'steward', nextAt: '2026-09-29T01:00:00.000Z' },
    });
    expect(steward.triggerFor(scope, now, [])).toBeUndefined();
  });

  it('接手了但没安排下一步：过了最小间隔才醒', () => {
    const { steward, scope, store } = setup(now);
    const id = store.steward.startRun(scope, '每日例行', 0);
    store.steward.finishRun(id, { status: 'idle', toolCalls: 0 });
    const { matter } = store.matters.upsert(scope, {
      kind: 'todo',
      title: '帮我盯着续保',
      fields: {},
      ledger: { assignee: 'steward' },
    });
    // 刚接手（updated_at 就是现在）：不醒
    expect(steward.triggerFor(scope, now, [])).toBeUndefined();
    // 把接手时间和上次运行时间都拨回 30 分钟前（上次运行早于接手）
    store.db
      .prepare('UPDATE matter SET updated_at = ? WHERE id = ?')
      .run('2026-09-30T01:30:00.000Z', matter.id);
    store.db.prepare("UPDATE steward_run SET started_at = '2026-09-30T01:00:00.000Z'").run();
    expect(steward.triggerFor(scope, now, [])).toContain('交给你的事还没动');
  });

  it('家人名下的事务管家不认领', () => {
    const { steward, scope, store } = setup(now);
    store.members.add(scope.householdId, { name: '老婆', role: 'adult' });
    const wife = store.households.listMembers(scope.householdId).find((m) => m.name === '老婆')!;
    const wifeScope = { householdId: scope.householdId, memberId: wife.id };
    store.matters.upsert(wifeScope, {
      kind: 'todo',
      title: '老婆自己的事',
      fields: {},
      ledger: { assignee: 'steward', nextAt: '2026-09-29T01:00:00.000Z' },
    });
    // 管家工作循环以 owner 的身份跑：owner 名下没有交给管家的事，不因它醒
    expect(steward.claimedTrigger(scope, now, 0)).toBeUndefined();
  });
});
