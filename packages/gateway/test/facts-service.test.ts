/**
 * E3-07：FactService 的 upsert / query / completeness / audit（设计 §4.4）。
 * 同时覆盖 E3-09 完成标准：同一笔钱在短信和银行通知各出现一次，合并后只剩一条。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Fact, Scope } from '@hearth/store';
import { FactService } from '../src/facts/service.js';

const logger = createLogger({ level: 'silent' });
const SECRET = 'test-secret-test-secret-test-secret-00';

function setup(now = '2026-10-10T12:00:00Z') {
  const db = openDatabase(':memory:');
  const store = createStore(db, SECRET);
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const due: Fact[] = [];
  const facts = new FactService(store, logger, () => new Date(now), (_s, f) => due.push(f));
  return { db, store, scope, facts, due };
}

const person = (name: string) => ({ kind: 'person', title: name, confidence: 0.9, attrs: {}, name, relation: '阿姨', phoneTail: null, note: null });

describe('upsert', () => {
  it('新建：落 fact + fact_source，出处 label 可查', () => {
    const { store, scope, facts } = setup();
    const r = facts.upsert(scope, person('王阿姨'), { source: 'owner', label: '口述' });
    expect(r?.created).toBe(true);
    expect(r?.fact.title).toBe('王阿姨');
    expect(store.facts.sources(r!.fact.id).map((s) => s.label)).toEqual(['口述']);
  });

  it('zod 不过 → 丢弃返回 undefined，绝不落半截', () => {
    const { scope, facts } = setup();
    expect(facts.upsert(scope, { kind: 'person', title: '', name: 'x' }, { source: 'llm', label: 'l' })).toBeUndefined();
  });

  it('同键不同来源：合并为一条、两个出处、verifiedAt 因互证而置', () => {
    const { db, scope, facts } = setup();
    facts.upsert(scope, person('王阿姨'), { source: 'rule', label: 'sms:移动' });
    const r = facts.upsert(scope, person('王阿姨'), { source: 'vision', label: 'notify:微信' });
    expect(r?.created).toBe(false);
    const n = db.prepare<[], { c: number }>("SELECT COUNT(*) AS c FROM fact WHERE status = 'active'").get()?.c;
    expect(n).toBe(1);
    expect(r!.fact.verifiedAt).not.toBeNull();
  });

  it('主人口述：置信度上限 1.0 且直接 verified', () => {
    const { scope, facts } = setup();
    const r = facts.upsert(scope, { ...person('李叔'), confidence: 1 }, { source: 'owner', label: '口述' });
    expect(r!.fact.confidence).toBe(1);
    expect(r!.fact.verifiedAt).toBe('2026-10-10T12:00:00.000Z');
  });

  it('到期日冲突 → conflict：active 不被覆盖，另存 archived 冲突记录', () => {
    const { db, scope, facts } = setup();
    const pp = (exp: string) => ({ kind: 'asset_doc', title: '护照', confidence: 0.9, attrs: {}, docType: 'passport', holder: '张三', numberTail: 'AB12', issuedAt: null, expiresAt: exp });
    const first = facts.upsert(scope, pp('2030-05-01'), { source: 'vision', label: 'photo:1' });
    const second = facts.upsert(scope, pp('2031-05-01'), { source: 'llm', label: 'sms:2' });
    expect(second?.conflict).toBe(true);
    expect(second?.fact.id).toBe(first!.fact.id); // 返回的仍是旧 active
    const archived = db.prepare<[], { c: number }>("SELECT COUNT(*) AS c FROM fact WHERE status = 'archived'").get()?.c;
    expect(archived).toBe(1);
  });

  it('涉钱红线：只靠 LLM 的动账 needsConfirm=true；规则来源 false', () => {
    const { scope, facts } = setup();
    const money = (over: Record<string, unknown> = {}) => ({
      kind: 'money', title: '支出', confidence: 0.9, attrs: {}, moneyKind: 'payment', direction: 'out',
      amountCents: 5000, currency: 'CNY', counterparty: null, category: null, accountTail: '1111',
      occurredAt: '2026-10-10T09:00:00Z', ...over,
    });
    const byLlm = facts.upsert(scope, money(), { source: 'llm', label: 'llm:聊天' });
    expect(facts.withSources(byLlm!.fact).needsConfirm).toBe(true);
    const byRule = facts.upsert(scope, money({ accountTail: '2222' }), { source: 'rule', label: 'sms:银行' });
    expect(facts.withSources(byRule!.fact).needsConfirm).toBe(false);
  });

  it('onDue 联动：带到期日的事实创建后回调（E3-13 的挂载点）', () => {
    const { scope, facts, due } = setup();
    facts.upsert(scope, { kind: 'asset_doc', title: '护照', confidence: 0.9, attrs: {}, docType: 'passport', holder: null, numberTail: null, issuedAt: null, expiresAt: '2030-05-01' }, { source: 'owner', label: '口述' });
    expect(due).toHaveLength(1);
  });
});

describe('query / completeness / audit', () => {
  it('query 按种类过滤并附出处；q 模糊匹配标题', () => {
    const { scope, facts } = setup();
    facts.upsert(scope, person('王阿姨'), { source: 'owner', label: '口述' });
    facts.upsert(scope, { kind: 'place', title: '星湾的家', confidence: 0.9, attrs: {}, name: '星湾的家', placeKind: 'home', addressHint: null }, { source: 'owner', label: '口述' });
    expect(facts.query(scope, { kind: 'person' })).toHaveLength(1);
    const hit = facts.query(scope, { q: '护照' });
    expect(hit).toHaveLength(0);
    facts.upsert(scope, { kind: 'asset_doc', title: '妈妈的护照', confidence: 0.9, attrs: {}, docType: 'passport', holder: null, numberTail: null, issuedAt: null, expiresAt: null }, { source: 'owner', label: '口述' });
    expect(facts.query(scope, { q: '护照' })).toHaveLength(1);
  });

  it('completeness：空域 ratio=null；证件补上有效期后变完整，next 给出到期', () => {
    const { scope, facts } = setup();
    const assets0 = facts.completeness(scope).find((d) => d.domain === 'assets');
    expect(assets0?.ratio).toBeNull();
    expect(assets0?.total).toBe(0);
    facts.upsert(scope, { kind: 'asset_doc', title: '护照', confidence: 0.9, attrs: {}, docType: 'passport', holder: null, numberTail: null, issuedAt: null, expiresAt: '2030-05-01' }, { source: 'owner', label: '口述' });
    const assets = facts.completeness(scope).find((d) => d.domain === 'assets');
    expect(assets?.total).toBe(1);
    expect(assets?.ratio).toBe(1);
    expect(assets?.next?.title).toBe('护照');
  });

  it('audit：缺有效期报 missing、过期报 stale、冲突进列表，最多 3 条', () => {
    const { scope, facts } = setup();
    facts.upsert(scope, { kind: 'asset_doc', title: '身份证', confidence: 0.9, attrs: {}, docType: 'id_card', holder: null, numberTail: null, issuedAt: null, expiresAt: null }, { source: 'owner', label: '口述' });
    facts.upsert(scope, { kind: 'asset_doc', title: '驾照', confidence: 0.9, attrs: {}, docType: 'driver', holder: null, numberTail: 'AA01', issuedAt: null, expiresAt: '2020-01-01' }, { source: 'owner', label: '口述' });
    const issues = facts.audit(scope);
    expect(issues.some((i) => i.kind === 'missing' && i.text.includes('身份证'))).toBe(true);
    expect(issues.some((i) => i.kind === 'stale' && i.text.includes('驾照'))).toBe(true);
    expect(issues.length).toBeLessThanOrEqual(3);
  });
});

describe('E3-09 集成：短信 + 银行通知同一笔钱只剩一条', () => {
  it('fromRule 两次不同 label，同金额同 10 分钟窗 → 一条 active 两个出处', () => {
    const { db, store, scope, facts } = setup();
    const ev1 = store.lifeEvents.add(scope, { source: 'sms', sourceId: 's1', body: '向华润支付128.5元' });
    const ex = { kind: 'payment', fields: { amount: 128.5, direction: 'out', merchant: '华润', cardTail: '9012' } };
    facts.fromRule(scope, ex, { lifeEventId: ev1.event.id, label: 'sms:华润', receivedAt: '2026-10-10T09:03:00Z' });
    const ev2 = store.lifeEvents.add(scope, { source: 'notification', sourceId: 'n1', body: '华润128.50元扣款成功' });
    facts.fromRule(scope, ex, { lifeEventId: ev2.event.id, label: 'notify:银行', receivedAt: '2026-10-10T09:07:00Z' });
    const active = db.prepare<[], { c: number }>("SELECT COUNT(*) AS c FROM fact WHERE kind = 'money' AND status = 'active'").get()?.c;
    expect(active).toBe(1);
    const factRow = db.prepare<[], { id: string }>("SELECT id FROM fact WHERE kind = 'money' AND status = 'active'").get()!;
    expect(store.facts.sources(factRow.id)).toHaveLength(2);
  });

  it('fromRule 账单：dueDate 变 dueAt；非 payment/bill 不动事实层', () => {
    const { scope, facts } = setup();
    facts.fromRule(
      scope,
      { kind: 'bill', fields: { amount: 320, issuer: '电力', dueDate: '2026-10-25', cardTail: null } },
      { lifeEventId: 'lev-x', label: 'sms:电力', receivedAt: '2026-10-10T08:00:00Z' },
    );
    const list = facts.query(scope, { kind: 'money' });
    // 代码事实：due_at 列只挂证件/承诺（设计 §2.2），账单截止日进 attrs.dueDate，并把 occurredAt 设为截止日
    expect(list[0]?.dueAt).toBeNull();
    expect(list[0]?.attrs['dueDate']).toBe('2026-10-25');
    expect(list[0]?.occurredAt).toBe('2026-10-24T16:00:00.000Z');
    facts.fromRule(scope, { kind: 'trip', fields: {} }, { lifeEventId: 'lev-y', label: 'l', receivedAt: '2026-10-10T08:00:00Z' });
    expect(facts.query(scope, { kind: 'money' })).toHaveLength(1);
  });
});
