/**
 * E3-11 事实账本工具：facts_query / facts_upsert。
 * 黄金样例直接对内联表跑 zod（双端契约文件 golden-args.json 只收离线可执行的工具，
 * facts 两个必须连家里 Hearth，端上 validate 一律拒收，放进去会把 Android 契约测试带红——见 R13 偏差）。
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger, factInputSchema } from '@hearth/core';
import { z } from 'zod';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { factsQuery, factsUpsert } from '../src/tools/facts.js';
import type { ToolContext } from '../src/tool.js';

let store: Store;
let scope: Scope;

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
});

const ctx = (): ToolContext => ({
  householdId: scope.householdId,
  memberId: scope.memberId,
  engineId: 'test',
  origin: 'schedule',
  timezone: 'Asia/Shanghai',
  store,
  logger: createLogger({ level: 'silent' }),
  now: () => new Date('2026-10-11T02:00:00.000Z'),
  butler: {
    briefing: () => ({ headline: '', items: [], spending: null, yesterday: null }),
    focusGoals: () => [],
    goals: () => [],
    onMatterChanged: () => {},
  },
});

// ---------------- 黄金样例（参数级：该过的过、该拒的拒） ----------------

const GOLDEN: Array<{ tool: string; args: unknown; valid: boolean }> = [
  { tool: 'facts_query', args: {}, valid: true },
  { tool: 'facts_query', args: { kind: 'money' }, valid: true },
  { tool: 'facts_query', args: { kind: 'asset_doc', dueWithinDays: 30, limit: 10 }, valid: true },
  { tool: 'facts_query', args: { kind: 'bank' }, valid: false },
  { tool: 'facts_query', args: { dueWithinDays: 0 }, valid: false },
  { tool: 'facts_query', args: { dueWithinDays: 731 }, valid: false },
  { tool: 'facts_query', args: { limit: 0 }, valid: false },
  { tool: 'facts_query', args: { limit: 31 }, valid: false },
  { tool: 'facts_query', args: { q: 'x'.repeat(41) }, valid: false },
  { tool: 'facts_upsert', args: { fact: { kind: 'asset_doc', title: '护照', docType: 'passport' } }, valid: true },
  { tool: 'facts_upsert', args: {}, valid: false },
  { tool: 'facts_upsert', args: { fact: '护照' }, valid: false },
];

describe('facts 工具黄金样例', () => {
  const schemas: Record<string, z.ZodTypeAny> = {
    facts_query: z.object(factsQuery.input),
    facts_upsert: z.object(factsUpsert.input),
  };
  for (const g of GOLDEN) {
    it(`${g.tool} ${JSON.stringify(g.args)} → ${g.valid ? '通过' : '拒收'}`, () => {
      expect(schemas[g.tool]!.safeParse(g.args).success).toBe(g.valid);
    });
  }
});

// ---------------- 行为 ----------------

describe('facts_query 查询', () => {
  it('空账本：如实说没查到', async () => {
    const r = await factsQuery.run({ limit: 10 }, ctx());
    expect(r.text).toContain('没有查到');
  });

  it('带出处、到期日和待确认标记', async () => {
    const f = store.facts.insert(scope, {
      kind: 'asset_doc',
      title: '护照',
      attrs: { docType: 'passport' },
      confidence: 0.5,
      dedupeKey: 'passport:t',
      dueAt: '2027-05-01T00:00:00.000Z',
    });
    store.facts.addSource(f.id, { label: '相册 image:abcd1234' });
    const r = await factsQuery.run({ kind: 'asset_doc', limit: 10 }, ctx());
    expect(r.text).toContain('[证件资产] 护照');
    expect(r.text).toContain('到期 2027-05-01');
    expect(r.text).toContain('（待确认）');
    expect(r.text).toContain('相册 image:abcd1234');
  });

  it('已核对的不标待确认', async () => {
    store.facts.insert(scope, {
      kind: 'person',
      title: '房东',
      attrs: { name: '房东' },
      confidence: 0.6,
      dedupeKey: 'person:房东',
      verifiedAt: '2026-10-01T00:00:00.000Z',
    });
    const r = await factsQuery.run({ q: '房东', limit: 10 }, ctx());
    expect(r.text).not.toContain('待确认');
  });
});

describe('facts_upsert 入账', () => {
  let lastCall: { raw: unknown; label: string } | undefined;
  const svc = (ok: boolean, extra: { created?: boolean; conflict?: boolean } = {}) => ({
    facts: {
      upsert: (_s: Scope, raw: unknown, label: string) => {
        lastCall = { raw, label };
        return ok
          ? {
              ok: true as const,
              factId: 'fct-1',
              created: extra.created ?? true,
              conflict: extra.conflict ?? false,
            }
          : { ok: false as const, error: 'kind 不在六类里' };
      },
    },
  });

  it('服务未注入：如实说没启用', async () => {
    expect((await factsUpsert.run({ fact: { kind: 'person', title: 'x' } }, ctx())).text).toContain('未启用');
  });

  it('入账成功：置信度补 1、文案是已记进账本；出处标主人口述', async () => {
    const c = { ...ctx(), services: svc(true) };
    const r = await factsUpsert.run({ fact: { kind: 'asset_doc', title: '护照', docType: 'passport' } }, c);
    expect(r.text).toContain('已记进账本');
    expect(lastCall?.label).toContain('主人口述');
    expect((lastCall?.raw as Record<string, unknown>)['confidence']).toBe(1);
  });

  it('合并 / 冲突 / 校验失败各回各话术', async () => {
    const merged = { ...ctx(), services: svc(true, { created: false }) };
    expect((await factsUpsert.run({ fact: { title: 'x' } }, merged)).text).toContain('已合并');
    const conflict = { ...ctx(), services: svc(true, { conflict: true }) };
    expect((await factsUpsert.run({ fact: { title: 'x' } }, conflict)).text).toContain('对不上');
    const bad = { ...ctx(), services: svc(false) };
    expect((await factsUpsert.run({ fact: { title: 'x' } }, bad)).text).toContain('没有入账');
  });

  it('工具描述里写明：证件号只写后 4 位（隐私红线提示语在文案里）', () => {
    expect(factsUpsert.description).toContain('后 4 位');
  });

  it('factInputSchema 反例：动账缺字段进不了门（工具层再宽松，服务层 zod 兜底）', () => {
    expect(factInputSchema.safeParse({ kind: 'money', title: '支出', confidence: 1 }).success).toBe(false);
  });
});
