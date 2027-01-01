/**
 * E3-13 截止联动：证件/承诺到期自动生成挂在事实上的事务并设 deadlineAt。
 * 窗口口径：还早于「提前 90 天」的不建；第 90 天整（差值 == 90d）建；91 天不建。
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Fact, Scope, Store } from '@hearth/store';
import { DUE_LEAD_MS, linkDueMatter } from '../src/facts/on-due.js';
import { FactService } from '../src/facts/service.js';

const logger = createLogger({ level: 'silent' });
const NOW = new Date('2026-10-11T04:00:00.000Z');
const DAY = 86_400_000;
const dueIn = (days: number) => new Date(NOW.getTime() + days * DAY).toISOString();

let store: Store;
let scope: Scope;

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
});

const putFact = (kind: Fact['kind'], title: string, dueAt: string | null): Fact =>
  store.facts.insert(scope, {
    kind,
    title,
    attrs: {},
    confidence: 0.9,
    dedupeKey: `${kind}:${title}`,
    dueAt,
  });

const matterCount = () =>
  store.db.prepare<[], { c: number }>('SELECT COUNT(*) AS c FROM matter').get()?.c ?? 0;

describe('linkDueMatter 90 天窗口', () => {
  it('证件到期前 89 天：建事务，kind=bill、deadlineAt=到期日、fact 列挂上', () => {
    const fact = putFact('asset_doc', '护照', dueIn(89));
    const r = linkDueMatter(store, scope, fact, NOW);
    expect(r.linked).toBe(true);
    const m = store.matters.get(scope, r.matterId!);
    expect(m?.kind).toBe('bill');
    expect(m?.title).toBe('护照 到期');
    expect(m?.dueAt).toBe(fact.dueAt);
    expect(m?.deadlineAt).toBe(fact.dueAt);
    const row = store.db
      .prepare<[string], { fact_kind: string; fact_id: string }>(
        'SELECT fact_kind, fact_id FROM matter WHERE id = ?',
      )
      .get(r.matterId!);
    expect(row?.fact_kind).toBe('asset_doc');
    expect(row?.fact_id).toBe(fact.id);
  });

  it('承诺到期：建 kind=todo 的事务，标题就是承诺本身', () => {
    const fact = putFact('commitment', '陪爸妈体检', dueIn(10));
    const r = linkDueMatter(store, scope, fact, NOW);
    expect(r.linked).toBe(true);
    const m = store.matters.get(scope, r.matterId!);
    expect(m?.kind).toBe('todo');
    expect(m?.title).toBe('陪爸妈体检');
  });

  it('边界：差值正好 90 天建，91 天不建（还早的不开）', () => {
    const ok = putFact('asset_doc', '驾照', dueIn(90));
    expect(linkDueMatter(store, scope, ok, NOW).linked).toBe(true);
    const far = putFact('asset_doc', '房产证', dueIn(91));
    expect(linkDueMatter(store, scope, far, NOW).linked).toBe(false);
    expect(matterCount()).toBe(1);
  });

  it('反例：没有到期日 / 到期日不是合法时间 → 都不建', () => {
    expect(linkDueMatter(store, scope, putFact('asset_doc', '身份证', null), NOW).linked).toBe(false);
    expect(linkDueMatter(store, scope, putFact('asset_doc', '坏数据', '明天'), NOW).linked).toBe(false);
    expect(matterCount()).toBe(0);
  });

  it('幂等：同一条事实重复联动只开一个事务', () => {
    const fact = putFact('asset_doc', '护照', dueIn(30));
    const a = linkDueMatter(store, scope, fact, NOW);
    const b = linkDueMatter(store, scope, fact, NOW);
    expect(b.matterId).toBe(a.matterId);
    expect(matterCount()).toBe(1);
  });

  it('到期日变了：deadlineAt 跟着走（DUE_LEAD_MS 就是 90 天）', () => {
    const fact = putFact('asset_doc', '护照', dueIn(60));
    const r = linkDueMatter(store, scope, fact, NOW);
    const moved = store.facts.update(scope, fact.id, { dueAt: dueIn(20) })!;
    expect(DUE_LEAD_MS).toBe(90 * DAY);
    const r2 = linkDueMatter(store, scope, moved, NOW);
    expect(r2.matterId).toBe(r.matterId);
    expect(store.matters.get(scope, r.matterId!)?.deadlineAt).toBe(moved.dueAt);
  });

  it('服务接线：FactService 带 onDue 时，写入证件即自动建事务', () => {
    const svc = new FactService(store, logger, () => NOW, (s, f) => {
      linkDueMatter(store, s, f, NOW);
    });
    const r = svc.upsert(
      scope,
      { kind: 'asset_doc', title: '行驶证', confidence: 0.9, docType: 'vehicle', expiresAt: '2026-11-20' },
      { source: 'owner', label: '主人口述' },
    );
    expect(r?.created).toBe(true);
    expect(matterCount()).toBe(1);
    const row = store.db
      .prepare<[], { title: string; deadline_at: string }>('SELECT title, deadline_at FROM matter')
      .get();
    expect(row?.title).toBe('行驶证 到期');
    expect(row?.deadline_at).toBeTruthy();
  });
});
