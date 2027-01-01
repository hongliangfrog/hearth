/**
 * R06 M3 CardService（SPEC §10.4）：出卡前的六道判断——校验→净化→静默→同 topic 合并→
 * Today 限量→入库。用 :memory: 库与固定时钟，不碰线上，也不起 HTTP。
 */
import { describe, expect, it } from 'vitest';
import type { CardInput } from '@hearth/core';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope } from '@hearth/store';
import { CardService, cardFingerprint } from '../src/cards/service.js';

const SECRET = 'test-secret-test-secret-test-secret-00';
const NOW = new Date('2026-10-10T08:00:00.000Z');

function setup(): { svc: CardService; scope: Scope } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const svc = new CardService({ store, logger: createLogger({ level: 'silent' }), now: () => NOW });
  return { svc, scope: { householdId: household.id, memberId: owner.id } };
}

/** 一份最小合法入参：带默认值的字段交给 schema 补。 */
function raw(topic: string, over: Partial<CardInput> = {}): unknown {
  return {
    topic,
    tag: { period: 'today', label: '今天', icon: 'clock' },
    headline: '交物业费',
    ...over,
  };
}

const META = { surface: 'today' as const, engineId: null, conversationId: null };

describe('CardService.present（R06 M3）', () => {
  it('合法入参入库：补身份与状态，list 能拉回', () => {
    const { svc, scope } = setup();
    const r = svc.present(scope, raw('property.fee'), META);
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    expect(r.merged).toBe(false);
    expect(r.card.id.startsWith('crd_')).toBe(true);
    expect(r.card.status).toBe('active');
    expect(r.card.v).toBe(1);
    expect(svc.list(scope, 'today', 10).map((c) => c.id)).toEqual([r.card.id]);
  });

  it('校验不过就拒收，错误是给模型看的中文（不截断）', () => {
    const { svc, scope } = setup();
    const r = svc.present(scope, raw('x', { headline: '太' }), META);
    expect(r.ok).toBe(false);
    if (r.ok) return;
    expect(r.error).toContain('headline');
  });

  it('同 topic 24 小时内的 active 卡合并更新，id 不变', () => {
    const { svc, scope } = setup();
    const first = svc.present(scope, raw('money'), META);
    expect(first.ok).toBe(true);
    if (!first.ok) return;
    const second = svc.present(scope, raw('money', { headline: '换了个标题' }), META);
    expect(second.ok).toBe(true);
    if (!second.ok) return;
    expect(second.merged).toBe(true);
    expect(second.card.id).toBe(first.card.id);
    expect(second.card.headline).toBe('换了个标题');
    // 合并只留一张
    expect(svc.list(scope, 'today', 10)).toHaveLength(1);
  });
});

describe('静默与限量', () => {
  it('topic 静默命中即拒；未静默的 topic 照常出', () => {
    const store = createStore(openDatabase(':memory:'), SECRET);
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: 'Asia/Shanghai',
      ownerName: 'o',
    });
    const scope: Scope = { householdId: household.id, memberId: owner.id };
    const svc = new CardService({ store, logger: createLogger({ level: 'silent' }), now: () => NOW });
    store.cards.mute(scope, 'bill', 'topic', null, null);
    expect(svc.present(scope, raw('bill'), META).ok).toBe(false);
    expect(svc.present(scope, raw('other'), META).ok).toBe(true);
  });

  it('24h 静默：未到点拒、过点放行（用可控时钟）', () => {
    const store = createStore(openDatabase(':memory:'), SECRET);
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: 'Asia/Shanghai',
      ownerName: 'o',
    });
    const scope: Scope = { householdId: household.id, memberId: owner.id };
    const until = new Date(NOW.getTime() + 3600_000).toISOString();
    const svc = new CardService({ store, logger: createLogger({ level: 'silent' }), now: () => NOW });
    store.cards.mute(scope, 'bill', '24h', until, null);
    expect(svc.present(scope, raw('bill'), META).ok).toBe(false);
    // 时钟推到静默到期之后
    const later = new CardService({
      store,
      logger: createLogger({ level: 'silent' }),
      now: () => new Date(NOW.getTime() + 2 * 3600_000),
    });
    expect(later.present(scope, raw('bill'), META).ok).toBe(true);
  });

  it('until_change：内容没变继续静默，变了才重新出', () => {
    const store = createStore(openDatabase(':memory:'), SECRET);
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: 'Asia/Shanghai',
      ownerName: 'o',
    });
    const scope: Scope = { householdId: household.id, memberId: owner.id };
    const svc = new CardService({ store, logger: createLogger({ level: 'silent' }), now: () => NOW });
    // 先出一张，拿它落库内容的指纹作为静默基线
    const seeded = svc.present(scope, raw('bill'), META);
    expect(seeded.ok).toBe(true);
    if (!seeded.ok) return;
    store.cards.mute(scope, 'bill', 'until_change', null, cardFingerprint(seeded.card));
    // 同内容再出 → 指纹命中静默 → 拒
    expect(svc.present(scope, raw('bill'), META).ok).toBe(false);
    // 换个标题 → 指纹变 → 不再静默（此例走同 topic 合并，仍算放行）
    expect(svc.present(scope, raw('bill', { headline: '内容变了' }), META).ok).toBe(true);
  });

  it('dismissed 后 24 小时内不再重复出同 topic', () => {
    const store = createStore(openDatabase(':memory:'), SECRET);
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: 'Asia/Shanghai',
      ownerName: 'o',
    });
    const scope: Scope = { householdId: household.id, memberId: owner.id };
    const svc = new CardService({ store, logger: createLogger({ level: 'silent' }), now: () => NOW });
    const first = svc.present(scope, raw('trip'), META);
    expect(first.ok).toBe(true);
    if (!first.ok) return;
    store.cards.setStatus(scope, first.card.id, 'dismissed');
    const again = svc.present(scope, raw('trip'), META);
    expect(again.ok).toBe(false);
    if (again.ok) return;
    expect(again.error).toContain('关过');
  });

  it('Today 版面满 6 张后，低优先级拒收、高优先级仍能出', () => {
    const { svc, scope } = setup();
    for (let i = 0; i < 6; i++) {
      expect(svc.present(scope, raw(`cap${String(i)}`, { priority: 0.5 }), META).ok).toBe(true);
    }
    expect(svc.present(scope, raw('low', { priority: 0.1 }), META).ok).toBe(false);
    expect(svc.present(scope, raw('high', { priority: 0.9 }), META).ok).toBe(true);
  });

  it('chat / notify 版面不受 Today 限量约束', () => {
    const { svc, scope } = setup();
    const chatMeta = { surface: 'chat' as const, engineId: 'dsh', conversationId: null };
    for (let i = 0; i < 8; i++) {
      expect(svc.present(scope, raw(`chat${String(i)}`, { priority: 0.1 }), chatMeta).ok).toBe(true);
    }
  });
});
