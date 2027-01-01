/**
 * ContextBuilder 接到真实存储上的 trace（需求 5.4、18.2、20.2）：
 * 稳定段逐字节不变（前缀缓存能命中）、trace 的入选 / 丢弃 / 引用 ID 与实际数据对得上、
 * 预算装不下时丢资料不丢规则。纯装配逻辑已在 context-builder.test.ts 覆盖。
 */
import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import {
  LARGE_MODEL_BUDGET,
  SMALL_MODEL_BUDGET,
  buildContext,
  buildContextWithTrace,
  buildStructuredContext,
  collectBlocks,
} from '../src/index.js';
import type { ContextBudget, Segment } from '../src/index.js';

const SECRET = 'test-secret-test-secret-test-secret-00';
const TZ = 'Asia/Shanghai';
/** 上海 10-07 09:00 与 21:45：同一天，不同时刻 */
const MORNING = new Date('2026-10-07T01:00:00.000Z');
const EVENING = new Date('2026-10-07T13:45:00.000Z');

function setup(): { store: Store; scope: Scope } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: TZ,
    ownerName: '主人',
  });
  return { store, scope: { householdId: household.id, memberId: owner.id } };
}

const budget = (over: Partial<ContextBudget> = {}): ContextBudget => ({
  matters: SMALL_MODEL_BUDGET.matters,
  memories: SMALL_MODEL_BUDGET.memories,
  tokens: SMALL_MODEL_BUDGET.tokens,
  ...over,
});

/** 一份"有记忆、有提醒、有事务"的情境，保证三段都有内容。 */
function seeded() {
  const { store, scope } = setup();
  const memory = store.memories.save(scope, { content: '女儿对花生过敏，幼儿园体检报告里写的' });
  store.reminders.create(scope, { title: '接女儿', dueAt: new Date('2026-10-07T05:00:00.000Z'), repeat: 'none' });
  store.reminders.create(scope, { title: '交物业费', dueAt: new Date('2026-10-07T15:00:00.000Z'), repeat: 'none' });
  const { matter } = store.matters.upsert(scope, {
    kind: 'parcel_pickup',
    title: '取快递',
    fields: {},
    dedupeKey: 'test:parcel:1',
  });
  return { store, scope, memoryId: memory.id, matterId: matter.id };
}

describe('稳定段逐字节不变（需求 18.2：前缀缓存）', () => {
  it('同一天里只改时刻，stable 段完全相同', () => {
    const { store, scope } = seeded();
    const a = buildStructuredContext(store, scope, TZ, '花生', budget(), MORNING)!;
    const b = buildStructuredContext(store, scope, TZ, '花生', budget(), EVENING)!;
    expect(a.v).toBe(1);
    expect(a.stable).toBe(b.stable);
    // 日期只到天，所以这一行也不变
    expect(a.dynamic).toContain('- 今天：2026-10-07');
    expect(b.dynamic).toContain('- 今天：2026-10-07');
    // 但"接下来的提醒"确实变了（窗口从各自的时刻起算）
    expect(a.dynamic).not.toBe(b.dynamic);
    expect(a.dynamic).toContain('接女儿');
    expect(b.dynamic).not.toContain('接女儿');
  });

  it('稳定段永远是整份快照的最长前缀', () => {
    const { store, scope } = seeded();
    const built = buildContextWithTrace(store, scope, TZ, '花生', budget(), MORNING)!;
    const structured = buildStructuredContext(store, scope, TZ, '花生', budget(), MORNING)!;
    expect(built.text.startsWith(structured.stable)).toBe(true);
    expect(built.trace.included[0]!.id).toBe('rules');
    expect(built.trace.segments.stable.blocks).toBe(1);
    // 换天也一样（规则本身与时间无关）
    const nextWeek = buildContextWithTrace(store, scope, TZ, '花生', budget(), new Date('2026-10-12T01:00:00.000Z'))!;
    const head = (t: string) => t.slice(0, structured.stable.length);
    expect(head(nextWeek.text)).toBe(structured.stable);
  });

  it('真实快照的稳定块只有 rules，今天这一行是动态段', () => {
    const { store, scope } = seeded();
    const blocks = collectBlocks(store, scope, TZ, '花生', budget(), MORNING, []);
    expect(blocks.filter((b) => b.segment === 'stable').map((b) => b.id)).toEqual(['rules']);
    expect(blocks.find((b) => b.id === 'today')).toMatchObject({ segment: 'dynamic', text: '- 今天：2026-10-07' });
  });
});

describe('trace 与实际取到的数据对得上（需求 5.4、20.2）', () => {
  it('引用了记忆与事务的 ID，按前缀分类', () => {
    const { store, scope, memoryId, matterId } = seeded();
    const built = buildContextWithTrace(store, scope, TZ, '花生', budget(), MORNING)!;
    expect(built.trace.memoryIds).toEqual([memoryId]);
    expect(built.trace.matterIds).toEqual([matterId]);
    expect(built.trace.included.map((i) => i.id)).toEqual(
      expect.arrayContaining(['rules', 'today', 'reminders', 'matters', 'memories']),
    );
    const mem = built.trace.included.find((i) => i.id === 'memories')!;
    expect(mem.refs).toEqual([memoryId]);
    expect(built.text).toContain('女儿对花生过敏');
  });

  it('usedTokens 等于入选块之和，且不超过预算', () => {
    const { store, scope } = seeded();
    for (const tokens of [SMALL_MODEL_BUDGET.tokens, LARGE_MODEL_BUDGET.tokens, 100_000]) {
      const built = buildContextWithTrace(store, scope, TZ, '花生', budget({ tokens }), MORNING)!;
      expect(built.trace.budgetTokens).toBe(tokens);
      expect(built.trace.usedTokens).toBe(
        built.trace.included.reduce((s, i) => s + i.tokens, 0),
      );
      expect(built.trace.usedTokens).toBeLessThanOrEqual(tokens!);
    }
  });

  it('各段的块数与 token 数分别统计', () => {
    const { store, scope } = seeded();
    const built = buildContextWithTrace(store, scope, TZ, '花生', budget(), MORNING)!;
    const blocks = collectBlocks(store, scope, TZ, '花生', budget(), MORNING, []);
    expect(built.trace.dropped).toEqual([]); // 这份小情境在 1500 预算里装得下，下面的对拍才有意义
    const segmentOf = new Map(blocks.map((b) => [b.id, b.segment]));
    const sumOf = (s: Segment) =>
      built.trace.included.filter((i) => segmentOf.get(i.id) === s).reduce((acc, i) => acc + i.tokens, 0);
    const countOf = (s: Segment) => blocks.filter((b) => b.segment === s).length;

    for (const s of ['stable', 'dynamic', 'materials'] as const) {
      expect(built.trace.segments[s].blocks, s).toBe(countOf(s));
      expect(built.trace.segments[s].tokens, s).toBe(sumOf(s));
    }
    expect(
      built.trace.segments.stable.tokens +
        built.trace.segments.dynamic.tokens +
        built.trace.segments.materials.tokens,
    ).toBe(built.trace.usedTokens);
  });

  it('同样的输入两次装配结果一致（可回放）', () => {
    const { store, scope } = seeded();
    const one = buildContextWithTrace(store, scope, TZ, '花生', budget(), MORNING)!;
    const two = buildContextWithTrace(store, scope, TZ, '花生', budget(), MORNING)!;
    expect(two.text).toBe(one.text);
    expect(two.trace).toEqual(one.trace);
  });

  it('除规则和日期之外什么都没有时不注入（与旧行为一致）', () => {
    const { store, scope } = setup();
    expect(buildContextWithTrace(store, scope, TZ, '随便聊聊', budget(), MORNING)).toBeUndefined();
    expect(buildContext(store, scope, TZ, '随便聊聊', budget(), MORNING)).toBeUndefined();
    // 有一条记忆就注入
    store.memories.save(scope, { content: '主人喜欢喝茶' });
    expect(buildContext(store, scope, TZ, '喝茶', budget(), MORNING)).toContain('主人喜欢喝茶');
  });
});

describe('预算装不下时：丢资料不丢规则（需求 5.2）', () => {
  it('一条超长记忆挤不进预算时整块丢弃，规则与今天照旧', () => {
    const { store, scope } = setup();
    store.reminders.create(scope, { title: '接女儿', dueAt: new Date('2026-10-07T05:00:00.000Z'), repeat: 'none' });
    store.memories.save(scope, { content: `女儿对花生过敏。${'医嘱补充：'.repeat(4000)}` });

    const roomy = buildContextWithTrace(store, scope, TZ, '花生', budget({ tokens: 100_000 }), MORNING)!;
    const rules = roomy.trace.included.find((i) => i.id === 'rules')!;
    const fat = roomy.trace.included.find((i) => i.id === 'memories')!;
    expect(fat.tokens).toBeGreaterThan(rules.tokens);

    // 刚好够稳定段（占预算 40% 以内）但装不下那条记忆
    const tight = buildContextWithTrace(store, scope, TZ, '花生', budget({ tokens: Math.ceil(rules.tokens / 0.4) }), MORNING)!;
    expect(tight.trace.included.map((i) => i.id)).toContain('rules');
    expect(tight.trace.dropped.map((d) => d.id)).toEqual(['memories']);
    expect(tight.trace.dropped.every((d) => d.reason === 'budget')).toBe(true);
    expect(tight.text).toContain('你是这个家的管家');
    expect(tight.text).toContain('- 今天：2026-10-07');
    expect(tight.text).toContain('接女儿');
    expect(tight.text).not.toContain('花生');
    expect(tight.trace.usedTokens).toBeLessThanOrEqual(tight.trace.budgetTokens);
  });

  it('资料段优先级最低，先被丢；动态段还在', () => {
    const { store, scope } = setup();
    store.matters.upsert(scope, { kind: 'insurance_renewal', title: '续保', fields: {}, dedupeKey: 'test:ins:1' });
    store.memories.save(scope, { content: `车险到期日在三月。${'细节'.repeat(6000)}` });
    const full = buildContextWithTrace(store, scope, TZ, '到期', budget({ tokens: 100_000 }), MORNING)!;
    const rules = full.trace.included.find((i) => i.id === 'rules')!;
    const small = buildContextWithTrace(store, scope, TZ, '到期', budget({ tokens: Math.ceil(rules.tokens / 0.4) }), MORNING)!;
    expect(small.trace.dropped.map((d) => d.id)).toEqual(['memories']);
    expect(small.trace.included.map((i) => i.id)).toEqual(expect.arrayContaining(['rules', 'matters']));
    expect(small.text).toContain('续保');
    expect(small.text).not.toContain('到期日在三月');
  });

  it('预算小到连稳定段都装不下时，规则按 40% 上限被丢（不独占预算）', () => {
    const { store, scope } = seeded();
    const built = buildContextWithTrace(store, scope, TZ, '花生', budget({ tokens: 100 }), MORNING)!;
    expect(built.trace.dropped.map((d) => d.id)).toContain('rules');
    expect(built.trace.usedTokens).toBeLessThanOrEqual(100);
  });
});
