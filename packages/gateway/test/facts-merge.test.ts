/**
 * E3-06：事实合并纯函数（设计 §2.2）。TODO 要求 ≥20 条，其中多源动账合并 ≥5 条。
 * 全部纯函数，不碰库；每个关键分支都带反例。
 */
import { describe, expect, it } from 'vitest';
import type { FactInput } from '@hearth/core';
import {
  amountCentsOf,
  attrsOf,
  capConfidence,
  decideMerge,
  dedupeKeyOf,
  dueAtOf,
  isComplete,
  moneyNeedsConfirm,
  occurredAtOf,
  roundTo10Min,
} from '../src/facts/merge.js';

const money = (over: Partial<Extract<FactInput, { kind: 'money' }>> = {}): Extract<FactInput, { kind: 'money' }> => ({
  kind: 'money',
  title: '支出',
  confidence: 0.9,
  attrs: {},
  moneyKind: 'payment',
  direction: 'out',
  amountCents: 12850,
  currency: 'CNY',
  counterparty: null,
  category: null,
  accountTail: '9012',
  occurredAt: '2026-10-10T09:03:00Z',
  ...over,
});

describe('roundTo10Min', () => {
  it('取整到 10 分钟下界', () => {
    expect(roundTo10Min('2026-10-10T09:03:59Z')).toBe('2026-10-10T09:00:00.000Z');
    expect(roundTo10Min('2026-10-10T09:10:00Z')).toBe('2026-10-10T09:10:00.000Z');
  });
  it('坏日期退回小时前缀，不抛', () => {
    expect(roundTo10Min('not-a-date')).toBe('not-a-date'); // iso.slice(0,13)：不足 13 字符原样返回
  });
});

describe('dedupeKeyOf：多源动账互证键', () => {
  it('动账1：短信与银行通知同一笔（时间差 5 分钟）→ 同键', () => {
    const sms = money({ occurredAt: '2026-10-10T09:03:00Z', title: '短信记账' });
    const bank = money({ occurredAt: '2026-10-10T09:07:00Z', title: '银行推送' });
    expect(dedupeKeyOf(sms)).toBe(dedupeKeyOf(bank));
  });
  it('动账2：跨 10 分钟边界 → 不同键（不误合并）', () => {
    expect(dedupeKeyOf(money({ occurredAt: '2026-10-10T09:09:59Z' }))).not.toBe(
      dedupepeKeyOfGuard('2026-10-10T09:10:01Z'),
    );
  });
  it('动账3：金额不同 → 不同键', () => {
    expect(dedupeKeyOf(money({ amountCents: 100 }))).not.toBe(dedupeKeyOf(money({ amountCents: 101 })));
  });
  it('动账4：方向不同 → 不同键（收入≠支出）', () => {
    expect(dedupeKeyOf(money({ direction: 'in' }))).not.toBe(dedupeKeyOf(money({ direction: 'out' })));
  });
  it('动账5：尾号不同 → 不同键（同一商家两张卡）', () => {
    expect(dedupeKeyOf(money({ accountTail: '9012' }))).not.toBe(dedupeKeyOf(money({ accountTail: '3344' })));
  });
  it('title/confidence 不进键（来源只影响出处不影响身份）', () => {
    expect(dedupeKeyOf(money({ title: 'A', confidence: 0.4 }))).toBe(dedupeKeyOf(money({ title: 'B', confidence: 0.9 })));
  });
  it('证件：docType+持有人+号尾；到期日不进键', () => {
    const p = (over: Partial<Extract<FactInput, { kind: 'asset_doc' }>> = {}) =>
      ({ kind: 'asset_doc', title: '护照', confidence: 0.9, attrs: {}, docType: 'passport', holder: '张三', numberTail: 'AB12', issuedAt: null, expiresAt: '2030-05-01', ...over }) as Extract<FactInput, { kind: 'asset_doc' }>;
    expect(dedupeKeyOf(p({ expiresAt: '2031-05-01' }))).toBe(dedupeKeyOf(p()));
    expect(dedupeKeyOf(p({ holder: '李四' }))).not.toBe(dedupeKeyOf(p()));
  });
  it('健康：人+指标+测量日（同日多次复测合并）', () => {
    const h = (v: string) =>
      ({ kind: 'health', title: '血压', confidence: 0.9, attrs: {}, person: '爸', healthKind: 'checkup', metric: 'bp', value: v, unit: null, refRange: null, abnormal: false, measuredAt: '2026-10-10' }) as Extract<FactInput, { kind: 'health' }>;
    expect(dedupeKeyOf(h('130/85'))).toBe(dedupeKeyOf(h('140/90')));
  });
  it('承诺：谁/对谁/做什么/到期日；同天不同事不同键', () => {
    const c = (what: string) =>
      ({ kind: 'commitment', title: what, confidence: 0.9, attrs: {}, who: '我', toWhom: '物业', what, dueAt: '2026-10-20T00:00:00Z' }) as Extract<FactInput, { kind: 'commitment' }>;
    expect(dedupeKeyOf(c('交物业费'))).not.toBe(dedupeKeyOf(c('修纱窗')));
    expect(dedupeKeyOf(c('交物业费'))).toBe(dedupeKeyOf(c('交物业费')));
  });
  it('人按名字归一（大小写空格标点），地点按类型+名字', () => {
    const per = (name: string) => ({ kind: 'person', title: name, confidence: 0.9, attrs: {}, name, relation: null, phoneTail: null, note: null }) as Extract<FactInput, { kind: 'person' }>;
    expect(dedupeKeyOf(per(' 王 阿姨 '))).toBe(dedupeKeyOf(per('王阿姨')));
    const pl = (name: string) => ({ kind: 'place', title: name, confidence: 0.9, attrs: {}, name, placeKind: 'home', addressHint: null }) as Extract<FactInput, { kind: 'place' }>;
    expect(dedupeKeyOf(pl('星湾的家'))).toBe(dedupeKeyOf(pl('星湾的家')));
    expect(dedupeKeyOf(pl('星湾的家'))).not.toBe(dedupeKeyOf({ ...pl('星湾的家'), placeKind: 'work' } as Extract<FactInput, { kind: 'place' }>));
  });
});

function dedupepeKeyOfGuard(occurredAt: string): string {
  return dedupeKeyOf(money({ occurredAt }));
}

describe('dueAtOf / amountCentsOf / occurredAtOf / attrsOf', () => {
  it('证件 10 位日期按东八区零点解析', () => {
    const f = { kind: 'asset_doc', title: '护照', confidence: 0.9, attrs: {}, docType: 'passport', holder: null, numberTail: null, issuedAt: null, expiresAt: '2030-05-01' } as Extract<FactInput, { kind: 'asset_doc' }>;
    expect(dueAtOf(f)).toBe('2030-04-30T16:00:00.000Z');
  });
  it('承诺带 ISO dueAt 原样；其他种类无到期', () => {
    expect(dueAtOf({ kind: 'commitment', title: 't', confidence: 0.9, attrs: {}, who: '我', toWhom: null, what: 'w', dueAt: '2026-10-20T04:00:00Z' } as FactInput)).toBe('2026-10-20T04:00:00.000Z');
    expect(dueAtOf(money())).toBeNull();
  });
  it('坏日期字符串 → null，不抛', () => {
    expect(dueAtOf({ kind: 'asset_doc', title: 't', confidence: 0.9, attrs: {}, docType: 'other', holder: null, numberTail: null, issuedAt: null, expiresAt: '明天下午' } as FactInput)).toBeNull();
  });
  it('金额只有 money 有；发生时间 money/health 有', () => {
    expect(amountCentsOf(money())).toBe(12850);
    expect(amountCentsOf({ kind: 'place', title: 'x', confidence: 0.9, attrs: {}, name: 'x', placeKind: 'home', addressHint: null } as FactInput)).toBeNull();
    expect(occurredAtOf(money())).toBe('2026-10-10T09:03:00Z');
  });
  it('attrsOf 把专有字段并进 attrs', () => {
    const a = attrsOf(money({ counterparty: '华润' }));
    expect(a['counterparty']).toBe('华润');
    expect(a['kind']).toBeUndefined();
    expect(a['title']).toBeUndefined();
  });
});

describe('capConfidence', () => {
  it('主人口述可到 1.0', () => expect(capConfidence('money', 'owner', 1)).toBe(1));
  it('规则上限 0.95；视觉 0.85', () => {
    expect(capConfidence('money', 'rule', 0.99)).toBe(0.95);
    expect(capConfidence('health', 'vision', 0.99)).toBe(0.85);
  });
  it('涉钱红线：只靠 LLM 的动账上限 0.6（硬规则：两个来源互证才算数）', () => {
    expect(capConfidence('money', 'llm', 0.99)).toBe(0.6);
    expect(capConfidence('person', 'llm', 0.99)).toBe(0.8);
  });
  it('低于上限不放大；越界值钳进 [0,1]', () => {
    expect(capConfidence('person', 'owner', 0.3)).toBe(0.3);
    expect(capConfidence('person', 'owner', 5)).toBe(1);
    expect(capConfidence('person', 'owner', -2)).toBe(0);
  });
});

describe('decideMerge', () => {
  it('无已有 → create', () => {
    expect(decideMerge(undefined, { amountCents: 1, dueAt: null, confidence: 0.5, label: 'a' })).toEqual({ action: 'create', confidence: 0.5, corroborated: false });
  });
  it('同键新来源（不同 label）→ merge + 互证', () => {
    const r = decideMerge({ confidence: 0.6, amountCents: 12850, dueAt: null, sourceLabels: ['sms:银行'] }, { amountCents: 12850, dueAt: null, confidence: 0.9, label: 'notification:手机' });
    expect(r.action).toBe('merge');
    expect(r.corroborated).toBe(true);
    expect(r.confidence).toBe(0.9); // 取大
  });
  it('同一来源重复上报 → merge 但不算互证', () => {
    const r = decideMerge({ confidence: 0.9, amountCents: 1, dueAt: null, sourceLabels: ['sms:x'] }, { amountCents: 1, dueAt: null, confidence: 0.5, label: 'sms:x' });
    expect(r.corroborated).toBe(false);
    expect(r.confidence).toBe(0.9);
  });
  it('同键金额冲突 → conflict（不覆盖，交账本体检）', () => {
    const r = decideMerge({ confidence: 0.9, amountCents: 100, dueAt: null, sourceLabels: ['a'] }, { amountCents: 200, dueAt: null, confidence: 0.9, label: 'b' });
    expect(r.action).toBe('conflict');
  });
  it('到期日按日比较：同天不同时间不算冲突；跨天算', () => {
    const base = { confidence: 0.9, amountCents: null, sourceLabels: ['a'] };
    expect(decideMerge({ ...base, dueAt: '2030-05-01T00:00:00Z' }, { amountCents: null, dueAt: '2030-05-01T12:00:00Z', confidence: 0.9, label: 'b' }).action).toBe('merge');
    expect(decideMerge({ ...base, dueAt: '2030-05-01T00:00:00Z' }, { amountCents: null, dueAt: '2030-06-01T00:00:00Z', confidence: 0.9, label: 'b' }).action).toBe('conflict');
  });
});

describe('moneyNeedsConfirm（涉钱红线）', () => {
  it('只靠 LLM 且无互证 → 待确认', () => expect(moneyNeedsConfirm('money', 'llm', false)).toBe(true));
  it('LLM + 两源互证 → 免确认', () => expect(moneyNeedsConfirm('money', 'llm', true)).toBe(false));
  it('规则来源免确认', () => expect(moneyNeedsConfirm('money', 'rule', false)).toBe(false));
  it('非钱类不触发', () => expect(moneyNeedsConfirm('person', 'llm', false)).toBe(false));
});

describe('isComplete（完整度圆环判定）', () => {
  it('证件/承诺看到期日；承诺还要有 what', () => {
    expect(isComplete('asset_doc', {}, '2030-01-01')).toBe(true);
    expect(isComplete('asset_doc', {}, null)).toBe(false);
    expect(isComplete('commitment', { what: '修纱窗' }, '2026-10-20')).toBe(true);
    expect(isComplete('commitment', {}, '2026-10-20')).toBe(false);
  });
  it('健康要指标+数值；人要关系；钱要金额或时间；地点恒完整', () => {
    expect(isComplete('health', { metric: 'bp', value: '130/85' }, null)).toBe(true);
    expect(isComplete('health', { metric: 'bp', value: null }, null)).toBe(false);
    expect(isComplete('person', { relation: '妈' }, null)).toBe(true);
    expect(isComplete('money', { amountCents: 1 }, null)).toBe(true);
    expect(isComplete('money', {}, null)).toBe(false);
    expect(isComplete('place', {}, null)).toBe(true);
  });
});
