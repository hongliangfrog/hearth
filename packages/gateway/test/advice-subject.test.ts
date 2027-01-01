/**
 * 对象解析与指纹（SPEC §13.5）。每种 kind 至少 1 例；改 matter 的 dueAt 后指纹变化；
 * 他人的对象返回 undefined。ctx 用最小可用桩（store + butler.goals.get），沿用 cards-flow 的写法。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import type { CardInput, SubjectRef } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope } from '@hearth/store';
import type { AppContext } from '../src/context.js';
import { resolveSubject, isStale, topicSubjectId } from '../src/advice/subject.js';

const SECRET = 'test-secret-test-secret-00-test-secret';

function setup() {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  const second = store.members.add(household.id, { name: '家人', role: 'adult' });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const other: Scope = { householdId: household.id, memberId: second.id };
  const logger = createLogger({ level: 'silent' });
  const ctx = {
    store,
    logger,
    butler: {
      goals: {
        get: (id: string) =>
          id === 'money.bills' ? { id, title: '按时缴清家庭账单', tier: 'focus', why: '别逾期' } : undefined,
      },
    },
  } as unknown as AppContext;
  return { store, scope, other, ctx };
}

function cardPayload(): CardInput {
  return {
    topic: 'trip.plan',
    tag: { period: 'today', label: '今天', icon: 'travel' },
    tone: 'blue',
    headline: '11 月去三亚怎么最省',
    detail: '错峰订票加海口中转',
    blocks: [],
    actions: [],
    evidence: [],
    priority: 0.5,
  };
}

describe('resolveSubject（每种 kind）', () => {
  it('matter：读标题与截止，改 dueAt 后指纹变化', () => {
    const { store, scope, ctx } = setup();
    const up = store.matters.upsert(scope, {
      kind: 'trip',
      title: '11 月去三亚',
      detail: '带两个孩子',
      dueAt: '2026-09-21T00:00:00.000Z',
      fields: {},
      dedupeKey: 'dk_trip',
    });
    const ref: SubjectRef = { kind: 'matter', id: up.matter.id };
    const a = resolveSubject(ctx, scope, ref);
    expect(a?.title).toBe('11 月去三亚');
    expect(a?.text).toContain('带两个孩子');
    const fp1 = a?.fingerprint;
    store.matters.upsert(scope, {
      kind: 'trip',
      title: '11 月去三亚',
      dueAt: '2026-09-30T00:00:00.000Z',
      fields: {},
      dedupeKey: 'dk_trip',
    });
    const fp2 = resolveSubject(ctx, scope, ref)?.fingerprint;
    expect(fp2).not.toBe(fp1);
  });

  it('plan：里程碑数与完成数进指纹', () => {
    const { store, scope, ctx } = setup();
    const p = store.plans.create(scope, {
      title: '装修计划',
      why: '明年入住',
      milestones: [{ title: '定方案', due: null }, { title: '选材料', due: null }],
    });
    const r = resolveSubject(ctx, scope, { kind: 'plan', id: p.id });
    expect(r?.title).toBe('装修计划');
    expect(r?.text).toContain('定方案');
    expect(r?.text).toContain('选材料');
  });

  it('reminder：标题+备注进文本', () => {
    const { store, scope, ctx } = setup();
    const r = store.reminders.create(scope, {
      title: '缴燃气费',
      dueAt: new Date('2026-10-15T01:00:00.000Z'),
      repeat: 'monthly',
      note: '支付宝生活缴费',
    });
    const s = resolveSubject(ctx, scope, { kind: 'reminder', id: r.id });
    expect(s?.title).toBe('缴燃气费');
    expect(s?.text).toContain('支付宝生活缴费');
  });

  it('calendar：按 eventId 找窗口内事件', () => {
    const { store, scope, ctx } = setup();
    const from = new Date('2026-01-01T00:00:00.000Z');
    const to = new Date('2027-12-31T00:00:00.000Z');
    store.calendar.replaceWindow(scope, from, to, [
      { eventId: 'ev_001', title: '孩子家长会', location: '学校三楼', startAt: '2026-11-01T01:00:00.000Z', endAt: '2026-11-01T02:00:00.000Z', allDay: false },
    ]);
    const s = resolveSubject(ctx, scope, { kind: 'calendar', id: 'ev_001' });
    expect(s?.title).toBe('孩子家长会');
    expect(s?.text).toContain('学校三楼');
    expect(resolveSubject(ctx, scope, { kind: 'calendar', id: 'ev_none' })).toBeUndefined();
  });

  it('card：用 headline 作标题', () => {
    const { store, scope, ctx } = setup();
    const c = store.cards.create(scope, {
      topic: 'trip.plan',
      surface: 'today',
      payload: cardPayload(),
      priority: 0.5,
      sourceEngine: null,
      conversationId: null,
      expiresAt: null,
    });
    const s = resolveSubject(ctx, scope, { kind: 'card', id: c.id });
    expect(s?.title).toBe('11 月去三亚怎么最省');
    expect(s?.text).toContain('错峰订票');
  });

  it('goal：读配置宪章里的目标（非库表）', () => {
    const { ctx, scope } = setup();
    const s = resolveSubject(ctx, scope, { kind: 'goal', id: 'money.bills' });
    expect(s?.title).toBe('按时缴清家庭账单');
    expect(resolveSubject(ctx, scope, { kind: 'goal', id: 'no.such' })).toBeUndefined();
  });

  it('topic：不读库，subjectId 由标题派生、稳定', () => {
    const { ctx, scope } = setup();
    const s = resolveSubject(ctx, scope, { kind: 'topic', title: '要不要换电车' });
    expect(s?.id).toBe(topicSubjectId('要不要换电车'));
    expect(s?.title).toBe('要不要换电车');
    // 同标题两次一致；首尾空白不产生第二条
    expect(resolveSubject(ctx, scope, { kind: 'topic', title: '  要不要换电车  ' })?.id).toBe(s?.id);
  });

  it('缺 id / 缺 title → undefined；他人对象读不到', () => {
    const { store, scope, other, ctx } = setup();
    expect(resolveSubject(ctx, scope, { kind: 'matter' })).toBeUndefined();
    expect(resolveSubject(ctx, scope, { kind: 'topic' })).toBeUndefined();
    const up = store.matters.upsert(scope, { kind: 'k', title: '私事', fields: {} });
    expect(resolveSubject(ctx, other, { kind: 'matter', id: up.matter.id })).toBeUndefined();
  });
});

describe('isStale', () => {
  it('指纹不同 → stale；指纹相同且未超 7 天 → 不 stale', () => {
    const { store, scope, ctx } = setup();
    const up = store.matters.upsert(scope, { kind: 'trip', title: '出行', dueAt: '2026-09-21T00:00:00.000Z', fields: {}, dedupeKey: 'dk' });
    const ref: SubjectRef = { kind: 'matter', id: up.matter.id };
    const resolved = resolveSubject(ctx, scope, ref);
    if (!resolved) throw new Error('应能解析');
    const advice = store.advice.create(scope, {
      subjectKind: 'matter',
      subjectId: resolved.id,
      subjectTitle: resolved.title,
      fingerprint: resolved.fingerprint,
      disciplines: ['planning', 'finance', 'family'],
      conversationId: 'cnv_stale_test',
    });
    const now = new Date(advice.updatedAt);
    expect(isStale(advice, resolved, now)).toBe(false);
    const changed: SubjectRef = { kind: 'matter', id: resolved.id };
    store.matters.upsert(scope, { kind: 'trip', title: '出行', dueAt: '2026-09-30T00:00:00.000Z', fields: {}, dedupeKey: 'dk' });
    const resolved2 = resolveSubject(ctx, scope, changed);
    if (!resolved2) throw new Error('应能再解析');
    expect(isStale(advice, resolved2, now)).toBe(true);
    // 指纹相同但已超 7 天
    const later = new Date(now.getTime() + 8 * 86_400_000);
    expect(isStale(advice, resolved, later)).toBe(true);
  });
});
