/**
 * E3-10 看图结果补录进事实层：bill/receipt/id_doc/policy/medical/chat 逐类映射 + 反例。
 * 只测映射与落库，模型抽取本身在 vision-extract.test.ts。
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import type { FactKind, VisionExtract } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { FactService } from '../src/facts/service.js';
import { factsFromVision } from '../src/vision/to-facts.js';

const logger = createLogger({ level: 'silent' });
let store: Store;
let scope: Scope;
let facts: FactService;

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
  facts = new FactService(store, logger);
});

const ex = (type: VisionExtract['type'], fields: Record<string, unknown>, confidence = 0.9): VisionExtract => ({
  type,
  fields,
  summary: '测试摘要',
  confidence,
  needsConfirm: false,
});
const list = (kind: FactKind) => store.facts.list(scope, { kind, limit: 50 });
const label = 'image:test';

describe('factsFromVision 按类型补录', () => {
  it('账单：金额/机构/到期日/户号尾号进 money 事实', () => {
    const n = factsFromVision(
      facts,
      scope,
      ex('bill', { issuer: '国家电网', amount: 128.5, dueDate: '2026-10-25', accountTail: '9012' }),
      label,
    );
    expect(n).toBe(1);
    const f = list('money')[0];
    expect(f.title).toBe('国家电网 ¥128.5');
    expect(f.amountCents).toBe(12850);
    expect(f.attrs['dueDate']).toBe('2026-10-25');
    expect(f.attrs['accountTail']).toBe('9012');
  });

  it('反例：没有金额的账单、金额是文字的账单 → 一条都不落', () => {
    expect(factsFromVision(facts, scope, ex('bill', { issuer: '电网' }), label)).toBe(0);
    expect(factsFromVision(facts, scope, ex('bill', { amount: '一百二' }), label)).toBe(0);
    expect(list('money').length).toBe(0);
  });

  it('小票：merchant+amount+date → payment；重复同一张只有一条（合并）', () => {
    const e = ex('receipt', { merchant: '便利店', amount: 23.9, date: '2026-10-10' });
    expect(factsFromVision(facts, scope, e, label)).toBe(1);
    factsFromVision(facts, scope, e, label);
    expect(list('money').length).toBe(1);
  });

  it('护照：docType 归类、只存尾号、到期日落 dueAt 并触发事务联动', () => {
    let linked = 0;
    const svc = new FactService(store, logger, () => new Date(), () => {
      linked += 1;
    });
    const n = factsFromVision(
      svc,
      scope,
      ex('id_doc', { docType: '护照', holder: '张三', expiresAt: '2027-05-01', numberTail: '1234' }),
      label,
    );
    expect(n).toBe(1);
    const f = list('asset_doc')[0];
    expect(f.title).toBe('张三护照');
    expect(f.attrs['docType']).toBe('passport');
    expect(f.attrs['numberTail']).toBe('1234');
    expect(f.dueAt).not.toBeNull();
    expect(linked).toBe(1);
  });

  it('保单：renewDate 优先于 endDate 当到期日', () => {
    factsFromVision(
      facts,
      scope,
      ex('policy', { insurer: '平安', subject: '车险', renewDate: '2026-12-01', endDate: '2026-11-01', premium: 3200 }),
      label,
    );
    const f = list('asset_doc')[0];
    expect(f.title).toContain('平安保单');
    expect(f.dueAt).not.toBeNull();
    expect(f.attrs['premium']).toBe(3200);
  });

  it('化验单：每个指标一条 health；没有 name 的项跳过（反例）', () => {
    const n = factsFromVision(
      facts,
      scope,
      ex('medical', {
        person: '爸爸',
        date: '2026-10-01',
        items: [
          { name: '血压', value: '140/90', unit: 'mmHg', abnormal: true },
          { value: '无名字' },
          { name: '血糖', value: '6.2', unit: 'mmol/L' },
        ],
      }),
      label,
    );
    expect(n).toBe(2);
    const hs = list('health');
    expect(hs.some((h) => h.title.includes('血压') && h.attrs['abnormal'] === true)).toBe(true);
  });

  it('聊天约定：带日期的落成承诺并挂 dueAt；没有 what 的跳过（反例）', () => {
    const n = factsFromVision(
      facts,
      scope,
      ex('chat', {
        agreements: [
          { what: '周五把书还给图书馆', who: '老婆', when: '2026-10-16' },
          { who: '没承诺内容' },
          { what: '回头请你吃饭', when: '下礼拜' },
        ],
      }),
      label,
    );
    expect(n).toBe(2);
    const cs = list('commitment');
    const dated = cs.find((c) => c.title === '周五把书还给图书馆');
    expect(dated?.dueAt).not.toBeNull();
    const undated = cs.find((c) => c.title === '回头请你吃饭');
    expect(undated?.dueAt).toBeNull();
  });

  it('低置信度（OCR 对不上）照样入账，由事实层标待确认', () => {
    const e = ex('id_doc', { docType: '身份证', holder: '李四', expiresAt: '2030-01-01' }, 0.45);
    expect(factsFromVision(facts, scope, e, label)).toBe(1);
    const f = list('asset_doc')[0];
    expect(f.confidence).toBeLessThanOrEqual(0.5);
    expect(f.verifiedAt).toBeNull();
  });

  it('反例：other 类型不落任何事实', () => {
    expect(factsFromVision(facts, scope, ex('other', { anything: 1 }), label)).toBe(0);
    expect(store.facts.list(scope, { limit: 50 }).length).toBe(0);
  });
});
