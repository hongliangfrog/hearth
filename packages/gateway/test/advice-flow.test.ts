/**
 * R06 M7 专家顾问端到端（SPEC §13.8 集成测试）。
 * 不起 HTTP，直接 new AdviceService + 真实 store / ToolExecutor（构造照 cards-flow.test.ts）。
 * 覆盖：open 建任务与绑定会话且防连点、publish 落第 1 版、空话拒收、改期变 stale、
 * 重生成第 2 版需 changeNote、discussionContext、plan 一键执行幂等、他人 scope 读不到。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { TOOLS, ToolExecutor } from '@hearth/mcp-server';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope } from '@hearth/store';
import type { AppContext } from '../src/context.js';
import { ActionDispatcher } from '../src/cards/dispatcher.js';
import { AdviceService } from '../src/advice/service.js';

const SECRET = 'test-secret-test-secret-00-test-secret';

function setup() {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const logger = createLogger({ level: 'silent' });
  const tools = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger,
    timezone: 'Asia/Shanghai',
    autonomy: () => 'auto',
  });
  let notif = 0;
  const notifier = {
    send: async () => {
      notif++;
      return true;
    },
  };
  const ctx = {
    store,
    logger,
    tools,
    household: { id: household.id },
    notifier,
    tasks: { pump: () => {} },
    taskEngine: () => 'dsh',
    butler: { goals: { get: () => undefined } },
  } as unknown as AppContext;
  const advice = new AdviceService(ctx);
  const matter = store.matters.upsert(scope, {
    kind: '通用',
    title: '11 月出行安排',
    detail: '想趁年假带家人出去玩一趟',
    fields: {},
    dedupeKey: 'r06-advice-matter',
  }).matter;
  // open 后取这份建议的预选专业（发布校验要求 perspectives 全落在其中）
  const open = (ref: { kind: 'matter'; id: string }, o: { refresh?: boolean } = {}) =>
    advice.open(scope, ref, o);
  const discsOf = (adviceId: string): string[] =>
    store.advice.get(scope, adviceId)?.disciplines ?? [];
  return { store, scope, household, advice, ctx, matter, open, discsOf, notifRef: () => notif };
}

/** 用开出来的预选专业拼一份合法且具体的建议。 */
function payloadFor(discs: string[], extra: { changeNote?: string; vague?: boolean } = {}) {
  const points = extra.vague
    ? ['出行前要注意安全', '提前做好准备呀']
    : ['总额 3000 元以内', '提前 7 天官方 App 预订'];
  return {
    summary: '预算优先公共交通与平价住宿',
    because: ['因为你习惯把钱花在体验而非排场'],
    perspectives: discs.slice(0, 5).map((d, i) => ({
      discipline: d,
      headline: `第${String(i + 1)}视角要点`,
      points,
    })),
    tradeoffs: [{ between: [discs[0], discs[1]], text: '省钱要多等两天，赶时间会多花钱' }],
    plan: [
      {
        step: '明天上午把出行提醒排好',
        who: 'me',
        do: { kind: 'tool', name: 'reminder_create', args: { title: '11 月出行安排', due: '2026-11-01 09:00' } },
      },
    ],
    ...(extra.changeNote ? { changeNote: extra.changeNote } : {}),
  };
}

describe('AdviceService 端到端', () => {
  it('open 建任务与绑定会话；连点两次只有同一个任务', () => {
    const { store, scope, matter, open } = setup();
    const r1 = open({ kind: 'matter', id: matter.id });
    expect(r1.ok).toBe(true);
    if (!r1.ok) return;
    expect(r1.status).toBe('generating');
    expect(store.tasks.get(scope, r1.taskId ?? '')?.kind).toBe('advice');
    expect(store.conversations.get(scope, r1.conversationId)?.id).toBe(r1.conversationId);

    const r2 = open({ kind: 'matter', id: matter.id });
    expect(r2.ok).toBe(true);
    if (!r2.ok) return;
    expect(r2.adviceId).toBe(r1.adviceId);
    expect(r2.taskId).toBe(r1.taskId); // 防连点：没有重复建任务
  });

  it('会话绑定了建议：byConversation 命中（删除会话路由据此挡 409）', () => {
    const { store, scope, matter, open } = setup();
    const o = open({ kind: 'matter', id: matter.id });
    if (!o.ok) throw new Error('open 失败');
    // 删会话前先查这里：命中即挡 409（不级联删建议）。
    expect(store.advice.byConversation(scope, o.conversationId)?.id).toBe(o.adviceId);
    expect(store.advice.byConversation(scope, 'cnv_ffffffffffffffffffffffffffffffff')).toBeUndefined();
  });

  it('publish 落第 1 版；view 带专业 label；发一条通知', () => {
    const { scope, advice, matter, open, discsOf, notifRef } = setup();
    const o = open({ kind: 'matter', id: matter.id });
    if (!o.ok) throw new Error('open 失败');
    const pub = advice.publish(scope, o.conversationId, payloadFor(discsOf(o.adviceId)), 'butler');
    expect(pub.ok, JSON.stringify(pub)).toBe(true);
    if (!pub.ok) return;
    expect(pub.version).toBe(1);

    const v = advice.view(scope, o.adviceId);
    expect(v?.status).toBe('ready');
    expect(v?.current?.disciplines[0]?.label).toBeTruthy();
    expect(v?.current?.disclaimer).toBeUndefined(); // 出行不含受监管专业
    expect(notifRef()).toBe(1);
  });

  it('空话建议被拒收，原因含「太空泛」', () => {
    const { scope, advice, matter, open, discsOf } = setup();
    const o = open({ kind: 'matter', id: matter.id });
    if (!o.ok) throw new Error('open 失败');
    const pub = advice.publish(
      scope,
      o.conversationId,
      payloadFor(discsOf(o.adviceId), { vague: true }),
      'butler',
    );
    expect(pub.ok).toBe(false);
    if (pub.ok) return;
    expect(pub.error).toContain('太空泛');
  });

  it('改事务时间后 view.stale=true；refresh 出第 2 版需 changeNote', () => {
    const { store, scope, advice, matter, open, discsOf } = setup();
    const o = open({ kind: 'matter', id: matter.id });
    if (!o.ok) throw new Error('open 失败');
    const discs = discsOf(o.adviceId);
    expect(advice.publish(scope, o.conversationId, payloadFor(discs), 'butler').ok).toBe(true);

    // 主人改了事务的截止时间 → 指纹变了 → stale
    store.matters.upsert(scope, {
      kind: '通用',
      title: matter.title,
      detail: matter.detail,
      fields: {},
      dedupeKey: 'r06-advice-matter',
      dueAt: '2026-11-20',
    });
    expect(advice.view(scope, o.adviceId)?.stale).toBe(true);

    // refresh 重新生成（同一会话），第 2 版发布不带 changeNote 会被拒
    const r2 = open({ kind: 'matter', id: matter.id }, { refresh: true });
    expect(r2.ok && r2.conversationId === o.conversationId).toBe(true);
    const noNote = advice.publish(scope, o.conversationId, payloadFor(discs), 'butler');
    expect(noNote.ok).toBe(false);
    if (noNote.ok) return;
    expect(noNote.error).toContain('changeNote');
    const withNote = advice.publish(
      scope,
      o.conversationId,
      payloadFor(discs, { changeNote: '按新的出发时间重排了住宿' }),
      'butler',
    );
    expect(withNote.ok).toBe(true);
    if (!withNote.ok) return;
    expect(withNote.version).toBe(2);
  });

  it('discussionContext 含标题/综合结论/advice_publish；非绑定会话返回 undefined', () => {
    const { store, scope, advice, matter, open, discsOf } = setup();
    const o = open({ kind: 'matter', id: matter.id });
    if (!o.ok) throw new Error('open 失败');
    advice.publish(scope, o.conversationId, payloadFor(discsOf(o.adviceId)), 'butler');

    const block = advice.discussionContext(scope, o.conversationId);
    expect(block).toContain('11 月出行安排');
    expect(block).toContain('综合结论');
    expect(block).toContain('advice_publish');

    const other = store.conversations.create(scope, 'dsh', '无关会话');
    expect(advice.discussionContext(scope, other.id)).toBeUndefined();
  });

  it('plan 一键执行 reminder_create；同一 index 再点不重复建', async () => {
    const { store, scope, advice, ctx, matter, open, discsOf } = setup();
    const o = open({ kind: 'matter', id: matter.id });
    if (!o.ok) throw new Error('open 失败');
    advice.publish(scope, o.conversationId, payloadFor(discsOf(o.adviceId)), 'butler');

    const view = advice.view(scope, o.adviceId);
    expect(view?.current?.plan[0]?.do?.kind).toBe('tool');
    const dispatcher = new ActionDispatcher(ctx);
    const idem = `advice:${o.adviceId}:v${String(view?.version)}:0`;
    const call = { name: 'reminder_create', args: { title: '11 月出行安排', due: '2026-11-01 09:00' } };
    await dispatcher.runDo(call, scope, idem);
    await dispatcher.runDo(call, scope, idem);
    expect(store.reminders.list(scope)).toHaveLength(1);
  });

  it('他人 scope 读不到这份建议', () => {
    const { store, household, advice, matter, open } = setup();
    const o = open({ kind: 'matter', id: matter.id });
    if (!o.ok) throw new Error('open 失败');
    const second = store.members.add(household.id, { name: '家人', role: 'adult' });
    const otherScope: Scope = { householdId: household.id, memberId: second.id };
    expect(advice.view(otherScope, o.adviceId)).toBeUndefined();
  });
});
