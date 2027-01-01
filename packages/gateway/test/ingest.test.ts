/**
 * E3-02：统一入口 ingestLifeEvent（设计 §2.1）。
 * 单测覆盖 TODO 要求的三种情况：重复、合并、新建；另验 P0 兜底丢弃与打码。
 * 偏差说明：TODO 写"新建 core/src/life-event.ts"，代码事实把类型与仓储放在 store（repos/life-events.ts），按代码为准。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import { ingestLifeEvent } from '../src/ingest/index.js';

const logger = createLogger({ level: 'silent' });

function setup() {
  const db = openDatabase(':memory:');
  const store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  return { db, store, scope: { householdId: household.id, memberId: owner.id } };
}

describe('ingestLifeEvent 三种情况', () => {
  it('新建：首次写入返回 created，事件按字段落库', () => {
    const { store, scope } = setup();
    const out = ingestLifeEvent({ store, logger }, scope, {
      source: 'sms',
      sourceId: 'sms-1',
      title: '移动',
      body: '您本月话费 58 元',
      occurredAt: '2026-10-10T09:00:00Z',
    });
    expect(out.kind).toBe('created');
    if (out.kind !== 'created') return;
    expect(out.event.source).toBe('sms');
    expect(out.event.status).toBe('new');
    expect(out.event.tier).toBe('P2');
    expect(store.lifeEvents.findBySource(scope, 'sms', 'sms-1')).toBeDefined();
  });

  it('重复：同 (source, source_id) 再来一次返回 duplicate，表里只有一条', () => {
    const { store, scope } = setup();
    const input = { source: 'sms', sourceId: 'sms-2', body: '水电费已出账' };
    expect(ingestLifeEvent({ store, logger }, scope, input).kind).toBe('created');
    const again = ingestLifeEvent({ store, logger }, scope, input);
    expect(again.kind).toBe('duplicate');
    expect(store.db.prepare<[], { n: number }>('SELECT COUNT(*) AS n FROM life_event').get()?.n).toBe(1);
  });

  it('合并：72 小时内不同来源同指纹 → merged，新行挂到旧行名下', () => {
    const { store, scope } = setup();
    const first = ingestLifeEvent({ store, logger }, scope, {
      source: 'sms',
      sourceId: 'sms-3',
      body: '给房东转账 3500 元 备注10月房租',
    });
    expect(first.kind).toBe('created');
    const second = ingestLifeEvent({ store, logger }, scope, {
      source: 'notification',
      sourceId: 'n-3',
      body: '给房东转账3500元，备注10月房租', // 标点空格不同，规范化后同指纹
    });
    expect(second.kind).toBe('merged');
    if (second.kind !== 'merged') return;
    expect(second.event.mergedInto).toBe(first.kind === 'created' ? first.event.id : '');
    expect(second.event.status).toBe('merged');
  });

  it('72 小时窗口外不合并（repo 层自定义 now）', () => {
    const { store, scope } = setup();
    const t0 = new Date('2026-10-01T00:00:00Z');
    const a = store.lifeEvents.add(scope, { source: 'sms', sourceId: 's-a', body: '还信用卡 2000' }, t0);
    const later = new Date(t0.getTime() + 73 * 3_600_000);
    const b = store.lifeEvents.add(scope, { source: 'sms', sourceId: 's-b', body: '还信用卡 2000' }, later);
    expect(a.created).toBe(true);
    expect(b.merged).toBe(false); // 超窗，另立一条
    expect(b.created).toBe(true);
  });

  it('P0 兜底：验证码命中即丢弃，不落 life_event，记审计 tier.p0_leak', () => {
    const { store, scope } = setup();
    const out = ingestLifeEvent({ store, logger }, scope, {
      source: 'sms',
      sourceId: 'sms-9',
      body: '您的验证码是 864213，5 分钟内有效',
    });
    expect(out.kind).toBe('dropped_p0');
    expect(store.lifeEvents.findBySource(scope, 'sms', 'sms-9')).toBeUndefined();
    const leaks = store.db
      .prepare<[], { n: number }>("SELECT COUNT(*) AS n FROM audit WHERE action = 'tier.p0_leak'")
      .get()?.n;
    expect(leaks).toBe(1);
  });

  it('15–19 位长号码（卡号形态）没有"验证码"字样也被 P0 拦：宁丢不泄', () => {
    const { store, scope } = setup();
    const out = ingestLifeEvent({ store, logger }, scope, {
      source: 'owner',
      sourceId: 'say-1',
      body: '卡号 SF1234567890123456 记一下',
    });
    expect(out.kind).toBe('dropped_p0');
    expect(store.lifeEvents.findBySource(scope, 'owner', 'say-1')).toBeUndefined();
  });

  it('普通内容原样落库，不误伤（短数字、汉字都保留）', () => {
    const { store, scope } = setup();
    const out = ingestLifeEvent({ store, logger }, scope, {
      source: 'owner',
      sourceId: 'say-2',
      body: '周五 18:00 接孩子，带 2 号工具箱',
    });
    expect(out.kind).toBe('created');
    if (out.kind === 'created') expect(out.event.body).toBe('周五 18:00 接孩子，带 2 号工具箱');
  });
});
