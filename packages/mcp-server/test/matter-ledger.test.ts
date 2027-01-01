import { beforeEach, describe, expect, it } from 'vitest';
import { z } from 'zod';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import {
  matterCreate,
  matterDecide,
  matterHandoff,
  matterStep,
  matterWait,
} from '../src/tools/butler.js';
import type { ToolContext, ToolDef } from '../src/tool.js';

/*
 * B3（docs/TAKEOVER.md）：交接 / 等外部 / 请你决定 三个推进工具，
 * 与 matter_step 的「下一步」增强。每次推进都有事务进展（matter_event）与可撤销的管家日志。
 */

const TZ = 'Asia/Shanghai';
let store: Store;
let scope: Scope;

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: TZ, ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
});

const ctx = (): ToolContext => ({
  householdId: scope.householdId,
  memberId: scope.memberId,
  engineId: 'test',
  origin: 'schedule',
  timezone: TZ,
  store,
  logger: { info: () => {}, warn: () => {}, error: () => {}, debug: () => {} } as never,
  now: () => new Date('2026-09-28T02:00:00.000Z'), // 上海 9-28 10:00
  butler: {
    briefing: () => ({ headline: '', items: [], spending: null, yesterday: null }),
    focusGoals: () => [],
    goals: () => [],
    onMatterChanged: () => {},
  },
});

async function run<S extends z.ZodRawShape>(tool: ToolDef<S>, args: unknown) {
  const parsed = z.object(tool.input).strict().parse(args) as z.objectOutputType<S, z.ZodTypeAny>;
  return await tool.run(parsed, ctx());
}

beforeEach(() => {
  store.members.add(scope.householdId, { name: '老婆', role: 'adult' });
});

describe('matter_handoff 交接', () => {
  it('交给管家：负责人是管家，阶段回到进行中', async () => {
    const { matter } = store.matters.upsert(scope, {
      kind: 'todo',
      title: '车险续保',
      fields: {},
    });
    const r = await run(matterHandoff, { id: matter.id, to: '管家', note: '先整理去年保单' });
    expect(r.text).toContain('交给管家');
    const m = store.matters.get(scope, matter.id)!;
    expect(m.assignee).toBe('steward');
    expect(m.phase).toBe('active');
    expect(m.nextAction).toBe('先整理去年保单');
    // 有事务进展与可撤销的管家日志
    expect(store.matters.events(scope, m.id).map((e) => e.kind)).toContain('handoff');
    const log = store.journal.list(scope, new Date(0), new Date('2027-01-01'), 10)[0]!;
    expect(log.kind).toBe('matter.progress');
    expect(log.undo).toEqual({
      type: 'matter_ledger',
      matterId: m.id,
      before: { assignee: null, phase: 'active', waitingOn: null, nextAction: null },
    });
  });

  it('撤销交接：账本恢复到推进前（撤销行为在 @hearth/butler 的测试覆盖）', async () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: 'x', fields: {} });
    store.matters.patchLedger(scope, matter.id, { phase: 'waiting', waitingOn: '保险公司' });
    run(matterHandoff, { id: matter.id, to: '管家' });
    const log = store.journal
      .list(scope, new Date(0), new Date('2027-01-01'), 10)
      .find((e) => e.kind === 'matter.progress')!;
    expect(log.undo?.type).toBe('matter_ledger');
    expect(log.undo).toMatchObject({
      matterId: matter.id,
      before: { assignee: null, phase: 'waiting', waitingOn: '保险公司' },
    });
  });

  it('派给家人：负责人是成员 ID；交给“我”清空负责人', async () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '取快递', fields: {} });
    const wife = store.households.listMembers(scope.householdId).find((m) => m.name === '老婆')!;
    run(matterHandoff, { id: matter.id, to: '老婆' });
    expect(store.matters.get(scope, matter.id)?.assignee).toBe(wife.id);
    run(matterHandoff, { id: matter.id, to: '我' });
    expect(store.matters.get(scope, matter.id)?.assignee).toBeNull();
  });

  it('不存在的家人如实告知', async () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: 'x', fields: {} });
    const r = await run(matterHandoff, { id: matter.id, to: '外婆' });
    expect(r.text).toContain('没有叫“外婆”的成员');
  });
});

describe('matter_wait 等外部', () => {
  it('标记等待并安排催办，默认 3 天', async () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '车险续保', fields: {} });
    const r = await run(matterWait, { id: matter.id, on: '保险公司报价', note: '问出到没有' });
    expect(r.text).toContain('10-01');
    const m = store.matters.get(scope, matter.id)!;
    expect(m.phase).toBe('waiting');
    expect(m.waitingOn).toBe('保险公司报价');
    expect(m.nextAt).toBe('2026-10-01T02:00:00.000Z');
    expect(m.nextAction).toBe('催办 保险公司报价：问出到没有');
    expect(store.matters.events(scope, m.id).map((e) => e.kind)).toContain('waiting');
  });

  it('等待中的事务不会进入工作循环的到期扫描（nextAt 是催办时间，由循环决定动作）', async () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: 'x', fields: {} });
    run(matterWait, { id: matter.id, on: '学校', days: 2 });
    const due = store.matters.dueForNext('2026-09-30T03:00:00.000Z');
    expect(due.map((m) => m.id)).toContain(matter.id);
  });
});

describe('matter_decide 请你决定', () => {
  it('写入决定请求：阶段变为 decide，推送一条决定卡片', async () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '车险续保', fields: {} });
    const r = await run(matterDecide, {
      id: matter.id,
      question: '续哪家保险？',
      options: ['原保险公司', '平安报价'],
      suggest: '保障更全，贵 200 元',
    });
    const m = store.matters.get(scope, matter.id)!;
    expect(m.phase).toBe('decide');
    expect(m.nextAction).toBe('等你决定：续哪家保险？');
    const decision = m.fields['decision'] as { question: string; options: string[] };
    expect(decision.question).toBe('续哪家保险？');
    // 决定卡片推送给手机
    const nudges = store.nudges.active(scope, new Date(), 10);
    expect(nudges).toHaveLength(1);
    expect(nudges[0]?.category).toBe('matter.decide');
    expect(nudges[0]?.actions.map((a) => a.label)).toEqual(['原保险公司', '平安报价']);
    expect(r.text).toContain('管家建议');
  });

  it('同一个问题不重复推送', async () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: 'x', fields: {} });
    run(matterDecide, { id: matter.id, question: 'A 还是 B？', options: ['A', 'B'] });
    run(matterDecide, { id: matter.id, question: 'A 还是 B？', options: ['A', 'B'] });
    expect(store.nudges.active(scope, new Date(), 10)).toHaveLength(1);
  });
});

describe('matter_step 的下一步与 matter_create 的截止', () => {
  it('matter_create：有截止的交代事项同时进入截止兜底，第一步写进“下一步”', async () => {
    const r = await run(matterCreate, {
      title: '交研学费',
      due: '2026-10-15',
      steps: ['问老师缴费方式', '转账', '截图存档'],
    });
    const id = (r.data as { id: string }).id;
    const m = store.matters.get(scope, id)!;
    // 本地 10-15 20:00（当天截止的默认时间）
    expect(m.deadlineAt).toBe('2026-10-15T12:00:00.000Z');
    expect(m.nextAction).toBe('问老师缴费方式');
  });

  it('matter_step：勾步骤时可以更新下一步', async () => {
    const created = await run(matterCreate, {
      title: '续保',
      steps: ['整理保单', '比价', '下单'],
    });
    const id = (created.data as { id: string }).id;
    run(matterStep, { id, step: 1, done: true, next: '等平安报价', nextAt: '2026-10-02 18:00' });
    const m = store.matters.get(scope, id)!;
    expect(m.nextAction).toBe('等平安报价');
    expect(m.nextAt).toBe('2026-10-02T10:00:00.000Z');
  });

  it('matter_step：全部勾完仍会结案，不再写下一步', async () => {
    const created = await run(matterCreate, { title: '续保流程', steps: ['发通知', '下单'] });
    const id = (created.data as { id: string }).id;
    run(matterStep, { id, step: 1, done: true });
    const r = await run(matterStep, { id, step: 2, done: true, next: '多余的下一步' });
    expect(r.text).toContain('已结案');
    const m = store.matters.get(scope, id)!;
    expect(m.status).toBe('done');
    expect(m.nextAction).toBeNull();
  });
});
