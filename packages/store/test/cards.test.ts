/**
 * R06 M3 卡片存储层（SPEC §10.4）。用 :memory: 库，不碰线上：
 * 覆盖 create/get、listActive 的过期与优先级过滤、latestByTopic 时间窗、
 * updatePayload 保 id、setStatus 的 result COALESCE、expireDue、mute 覆盖与回读、scope 隔离。
 */
import { describe, expect, it } from 'vitest';
import type { CardInput, CardStatus } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';

const SECRET = 'test-secret-test-secret-test-secret-00';

function freshStore(): { store: Store; scope: Scope; other: Scope } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const second = store.members.add(household.id, { name: '家人', role: 'adult' });
  return {
    store,
    scope: { householdId: household.id, memberId: owner.id },
    other: { householdId: household.id, memberId: second.id },
  };
}

/** 构造一份合法 payload（CardInput 是 schema 的输出类型，带默认值的字段也得显式给全）。 */
function payload(topic: string, over: Partial<CardInput> = {}): CardInput {
  return {
    topic,
    tag: { period: 'today', label: '今天', icon: 'clock' },
    tone: 'blue',
    headline: '交物业费',
    blocks: [],
    actions: [],
    evidence: [],
    priority: 0.5,
    ...over,
  };
}

const SURF = 'today' as const;

describe('CardRepo（R06 M3）', () => {
  it('create 补身份与状态：crd_ 前缀、active、v1、payload 原样读回', () => {
    const { store, scope } = freshStore();
    const card = store.cards.create(scope, {
      topic: 'property.fee',
      surface: SURF,
      payload: payload('property.fee'),
      priority: 0.7,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    expect(card.id.startsWith('crd_')).toBe(true);
    expect(card.status).toBe('active');
    expect(card.v).toBe(1);
    expect(card.headline).toBe('交物业费');
    expect(card.priority).toBe(0.7);
    // get 读回同一张
    expect(store.cards.get(scope, card.id)?.id).toBe(card.id);
  });

  it('listActive 过滤过期与非 active，按优先级、创建时间倒序', () => {
    const { store, scope } = freshStore();
    const now = new Date('2026-10-10T08:00:00.000Z');
    const lo = store.cards.create(scope, {
      topic: 'a',
      surface: SURF,
      payload: payload('a'),
      priority: 0.3,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    const hi = store.cards.create(scope, {
      topic: 'b',
      surface: SURF,
      payload: payload('b'),
      priority: 0.9,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    // 已过期的活卡不出现
    store.cards.create(scope, {
      topic: 'c',
      surface: SURF,
      payload: payload('c', { expiresAt: '2026-10-09T00:00:00.000Z' }),
      priority: 1,
      sourceEngine: null,
      conversationId: null,
      expiresAt: '2026-10-09T00:00:00.000Z',
    });
    const list = store.cards.listActive(scope, SURF, 10, now);
    // 过期那张（c）不在；剩下按优先级倒序：hi(0.9) 先于 lo(0.3)
    expect(list.map((c) => c.id)).toEqual([hi.id, lo.id]);
  });

  it('latestByTopic 只认时间窗内最新的一张', () => {
    const { store, scope } = freshStore();
    store.cards.create(scope, {
      topic: 'money',
      surface: SURF,
      payload: payload('money'),
      priority: 0.5,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    const since = new Date(Date.now() - 24 * 3600_000).toISOString();
    expect(store.cards.latestByTopic(scope, 'money', since)?.topic).toBe('money');
    // 窗口往前推到过去之外 → 取不到
    const farFuture = new Date(Date.now() + 365 * 86400_000).toISOString();
    expect(store.cards.latestByTopic(scope, 'money', farFuture)).toBeUndefined();
    expect(store.cards.latestByTopic(scope, 'nope', since)).toBeUndefined();
  });

  it('updatePayload 换内容与优先级，id/createdAt 不动', () => {
    const { store, scope } = freshStore();
    const before = store.cards.create(scope, {
      topic: 't',
      surface: SURF,
      payload: payload('t'),
      priority: 0.4,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    const ok = store.cards.updatePayload(
      scope,
      before.id,
      payload('t', { headline: '换了标题' }),
      0.8,
    );
    expect(ok).toBe(true);
    const after = store.cards.get(scope, before.id);
    expect(after?.id).toBe(before.id);
    expect(after?.createdAt).toBe(before.createdAt);
    expect(after?.headline).toBe('换了标题');
    expect(after?.priority).toBe(0.8);
  });

  it('setStatus 的 result 省略时保留旧值（COALESCE）', () => {
    const { store, scope } = freshStore();
    const c = store.cards.create(scope, {
      topic: 't',
      surface: SURF,
      payload: payload('t'),
      priority: 0.5,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    expect(store.cards.setStatus(scope, c.id, 'done', '已排好 4 条')).toBe(true);
    expect(store.cards.get(scope, c.id)?.result).toBe('已排好 4 条');
    // 再改状态但不带 result → 保留上一次
    expect(store.cards.setStatus(scope, c.id, 'dismissed')).toBe(true);
    const after = store.cards.get(scope, c.id);
    expect(after?.status).toBe('dismissed');
    expect(after?.result).toBe('已排好 4 条');
  });

  it('expireDue 把到点的 active 卡翻成 expired，未到点的不动', () => {
    const { store, scope } = freshStore();
    const mk = (exp: string | null): void => {
      store.cards.create(scope, {
        topic: 'x',
        surface: SURF,
        payload: payload('x'),
        priority: 0.5,
        sourceEngine: null,
        conversationId: null,
        expiresAt: exp,
      });
    };
    mk('2026-10-01T00:00:00.000Z'); // 过期
    mk('2099-01-01T00:00:00.000Z'); // 未来
    mk(null); // 永不过期
    const n = store.cards.expireDue(new Date('2026-10-10T00:00:00.000Z'));
    expect(n).toBe(1);
  });

  it('mute 覆盖同一 topic，muteOf 回读最新一条', () => {
    const { store, scope } = freshStore();
    store.cards.mute(scope, 'money', '24h', '2026-10-11T00:00:00.000Z', null);
    expect(store.cards.muteOf(scope, 'money')?.mode).toBe('24h');
    store.cards.mute(scope, 'money', 'until_change', null, 'abc123');
    const m = store.cards.muteOf(scope, 'money');
    expect(m?.mode).toBe('until_change');
    expect(m?.fingerprint).toBe('abc123');
    expect(m?.untilAt).toBeNull();
    expect(store.cards.muteOf(scope, 'nope')).toBeUndefined();
  });

  it('scope 隔离：别人的卡取不到、改不动', () => {
    const { store, scope, other } = freshStore();
    const c = store.cards.create(scope, {
      topic: 't',
      surface: SURF,
      payload: payload('t'),
      priority: 0.5,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    expect(store.cards.get(other, c.id)).toBeUndefined();
    expect(store.cards.setStatus(other, c.id, 'done')).toBe(false);
    expect(store.cards.updatePayload(other, c.id, payload('t'), 0.9)).toBe(false);
    expect(store.cards.listActive(other, SURF, 10, new Date())).toHaveLength(0);
  });

  it('latestForConversation 取该会话最新一张', () => {
    const { store, scope } = freshStore();
    const conv = store.conversations.create(scope, 'dsh', '会话');
    store.cards.create(scope, {
      topic: 't1',
      surface: 'chat',
      payload: payload('t1'),
      priority: 0.5,
      sourceEngine: 'dsh',
      conversationId: conv.id,
      expiresAt: null,
    });
    const second = store.cards.create(scope, {
      topic: 't2',
      surface: 'chat',
      payload: payload('t2'),
      priority: 0.5,
      sourceEngine: 'dsh',
      conversationId: conv.id,
      expiresAt: null,
    });
    expect(store.cards.latestForConversation(scope, conv.id)?.id).toBe(second.id);
    expect(store.cards.latestForConversation(scope, 'cnv_none')).toBeUndefined();
  });

  it('status 值受表约束保护：写入非法状态被拒', () => {
    const { store, scope } = freshStore();
    const c = store.cards.create(scope, {
      topic: 't',
      surface: SURF,
      payload: payload('t'),
      priority: 0.5,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    // setStatus 只接受 done/dismissed/expired，这里绕过类型直接看 SQL 约束
    expect(() =>
      store.db.prepare('UPDATE card SET status = ? WHERE id = ?').run('bogus', c.id),
    ).toThrow();
    const still: CardStatus | undefined = store.cards.get(scope, c.id)?.status;
    expect(still).toBe('active');
  });
});
