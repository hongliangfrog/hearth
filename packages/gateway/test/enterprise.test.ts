import { describe, expect, it } from 'vitest';
import { createStore, isPaused, openDatabase } from '@hearth/store';
import { isTransient } from '../src/tasks.js';
import { PURPOSE_LABEL } from '../src/routes/account.js';

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  return { store, household, scope: { householdId: household.id, memberId: owner.id } };
}

describe('暂停管家（R1.2）', () => {
  it('到期前暂停、到期后自动恢复、forever 一直暂停', () => {
    const now = new Date('2026-09-30T02:00:00Z');
    expect(isPaused({}, now)).toBe(false);
    expect(isPaused({ pausedUntil: '2026-09-30T03:00:00Z' }, now)).toBe(true);
    expect(isPaused({ pausedUntil: '2026-09-30T01:00:00Z' }, now)).toBe(false);
    expect(isPaused({ pausedUntil: 'forever' }, now)).toBe(true);
    expect(isPaused({ pausedUntil: null }, now)).toBe(false);
  });

  it('偏好与暂停能存能读', () => {
    const { store, household } = setup();
    store.settings.set(household.id, {
      butlerPrefs: { quietStart: '23:00', quietEnd: '07:00', dailyLimit: 3, proactivity: 'quiet' },
      pausedUntil: 'forever',
    });
    expect(store.settings.get(household.id)).toMatchObject({
      butlerPrefs: { dailyLimit: 3, proactivity: 'quiet' },
      pausedUntil: 'forever',
    });
  });
});

describe('用量（R2.1）', () => {
  it('按用途汇总，统计云端次数', () => {
    const { store, scope } = setup();
    const base = {
      householdId: scope.householdId,
      memberId: scope.memberId,
      action: 'llm.request',
      decision: 'ok',
    };
    store.audit.write({
      ...base,
      actor: 'engine:native',
      zone: 'cloud',
      tokensIn: 100,
      tokensOut: 50,
    });
    store.audit.write({
      ...base,
      actor: 'engine:native',
      zone: 'cloud',
      tokensIn: 10,
      tokensOut: 5,
    });
    store.audit.write({ ...base, actor: 'engine:vision', zone: 'home', tokensIn: 300 });
    store.audit.write({ ...base, actor: 'engine:native', decision: 'deny' });
    const u = store.audit.usage(scope.householdId, new Date(Date.now() - 60_000));
    expect(u).toMatchObject({ calls: 3, tokens: 465, cloudCalls: 2 });
    expect(u.byPurpose).toEqual([
      { purpose: 'vision', calls: 1, tokens: 300 },
      { purpose: 'native', calls: 2, tokens: 165 },
    ]);
    expect(PURPOSE_LABEL['native']).toBe('对话');
  });
});

describe('任务重试（R3.4）', () => {
  it('只对暂时性失败重试', () => {
    expect(isTransient('模型暂时太忙了，请稍后再试')).toBe(true);
    expect(isTransient('连不上模型服务，请检查网络')).toBe(true);
    expect(isTransient('模型的访问密钥无效')).toBe(false);
    expect(isTransient(undefined)).toBe(false);
  });

  it('同一任务只重试一次，到点才被领取', () => {
    const { store, scope } = setup();
    const c = store.conversations.create(scope, 'butler');
    const t = store.tasks.create(scope, {
      engineId: 'butler',
      conversationId: c.id,
      title: 't',
      prompt: 'p',
    });
    const now = new Date();
    expect(store.tasks.claim(t.id, now)).toBe(true);
    expect(store.tasks.retryLater(t.id, 10 * 60_000, now)).toBe(true);
    expect(store.tasks.queued(5, now)).toHaveLength(0);
    const later = new Date(now.getTime() + 11 * 60_000);
    expect(store.tasks.queued(5, later).map((x) => x.id)).toEqual([t.id]);
    expect(store.tasks.claim(t.id, later)).toBe(true);
    expect(store.tasks.retryLater(t.id, 10 * 60_000, later)).toBe(false);
  });
});
