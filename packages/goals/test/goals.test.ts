import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { CapabilityRegistry, GoalService, parseCharter } from '../src/index.js';
import type { CapabilityScores, GoalOverrides } from '../src/index.js';

const example = readFileSync(
  resolve(import.meta.dirname, '../../../config/goals.example.yaml'),
  'utf8',
);

const noScores: CapabilityScores = { get: () => undefined };
const noOverrides: GoalOverrides = { get: () => undefined };

describe('目标宪章', () => {
  it('示例宪章可以通过校验', () => {
    const c = parseCharter(example);
    expect(c.goals.length).toBeGreaterThan(5);
    expect(c.goals.filter((g) => g.tier === 'focus').length).toBeLessThanOrEqual(c.maxFocus);
  });

  it('拒绝重复 id 与未知能力', () => {
    expect(() =>
      parseCharter(`version: 1
goals:
  - { id: a.b, title: 目标一, domain: money }
  - { id: a.b, title: 目标二, domain: money, requires: [not.exist] }
`),
    ).toThrow(/目标 id 重复[\s\S]*未知能力/);
  });
});

describe('GoalService', () => {
  const charter = parseCharter(example);

  it('能力不满足的目标强制休眠', () => {
    const svc = new GoalService(charter, new CapabilityRegistry(noScores), noOverrides);
    const math = svc.get('kids.math');
    expect(math?.effectiveTier).toBe('dormant');
    expect(math?.missing.map((m) => m.id)).toEqual([
      'ocr.handwriting',
      'reasoning.math_error_analysis',
    ]);
    expect(math?.canWake).toBe(false);
    // 宪章声明为 watch、但缺少能力的，同样被压为休眠
    expect(svc.get('money.weekly_review')?.effectiveTier).toBe('dormant');
  });

  it('只依赖内置能力的目标可以直接生效', () => {
    const svc = new GoalService(charter, new CapabilityRegistry(noScores), noOverrides);
    expect(svc.focus().map((g) => g.id)).toEqual([
      'money.anomaly',
      'money.bills',
      'money.tracking',
      'time.nothing_forgotten',
    ]);
  });

  it('评测达标后，休眠目标变为可唤醒；未达标线的不算', () => {
    const scores: CapabilityScores = {
      get: (id) =>
        ({
          'ocr.handwriting': { score: 0.9, evaluatedWith: 'qwen-32b', evaluatedAt: '2026-10-01' },
          'reasoning.math_error_analysis': {
            score: 0.85,
            evaluatedWith: 'qwen-32b',
            evaluatedAt: '2026-10-01',
          },
          'summarize.weekly': { score: 0.5, evaluatedWith: 'qwen-4b', evaluatedAt: '2026-10-01' },
        })[id],
    };
    const svc = new GoalService(charter, new CapabilityRegistry(scores), noOverrides);
    expect(svc.wakeable().map((g) => g.id)).toContain('kids.math');
    expect(svc.get('money.weekly_review')?.effectiveTier).toBe('dormant');
  });

  it('用户调整的层级优先于宪章', () => {
    const overrides: GoalOverrides = {
      get: (id) => (id === 'money.anomaly' ? { tier: 'watch' } : undefined),
    };
    const svc = new GoalService(charter, new CapabilityRegistry(noScores), overrides);
    expect(svc.get('money.anomaly')?.effectiveTier).toBe('watch');
  });

  it('按事务类型、消费类别、关键词关联目标，休眠目标不参与', () => {
    const svc = new GoalService(charter, new CapabilityRegistry(noScores), noOverrides);
    expect(svc.linkedGoals({ matterKind: 'bill' }).map((g) => g.id)).toEqual(['money.bills']);
    expect(svc.linkedGoals({ spendCategory: '医疗' }).map((g) => g.id)).toEqual([
      'health.checkups',
    ]);
    expect(svc.topTier({ matterKind: 'parcel' })).toBe('focus');
    expect(svc.topTier({ matterKind: 'appointment' })).toBe('focus'); // 同时关联 time（focus）与 health（watch），取最高
    expect(svc.linkedGoals({ text: '孩子数学试卷' })).toEqual([]); // kids.math 休眠
  });

  it('重点目标不能超过上限', () => {
    const svc = new GoalService(
      { ...charter, maxFocus: 4 },
      new CapabilityRegistry(noScores),
      noOverrides,
    );
    expect(svc.canSetFocus('health.checkups')).toBe(false);
    expect(svc.canSetFocus('money.bills')).toBe(true); // 已是重点，不占新名额
  });
});
