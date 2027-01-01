/**
 * R06 M3 端到端（SPEC §10.4 line 763）：出卡 → 列表 → 点批量按钮 → 撤销 → 幂等。
 * 不起 HTTP，直接 new CardService / ActionDispatcher + 真实 ToolExecutor（构造照 bootstrap 184 行）。
 */
import { describe, expect, it } from 'vitest';
import type { CardInput } from '@hearth/core';
import { createLogger } from '@hearth/core';
import { undoJournalEntry } from '@hearth/butler';
import { PolicyEngine } from '@hearth/policy';
import { TOOLS, ToolExecutor } from '@hearth/mcp-server';
import { createStore, openDatabase } from '@hearth/store';
import type { AppContext } from '../src/context.js';
import { ActionDispatcher } from '../src/cards/dispatcher.js';
import { CardService } from '../src/cards/service.js';

const SECRET = 'test-secret-test-secret-00-test-secret';
const NOW = new Date('2026-10-10T00:00:00.000Z');

function setup() {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  const logger = createLogger({ level: 'silent' });
  // auto 档：白名单写工具直接执行（status=ok 并产出可撤销日志），不走待确认
  const tools = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger,
    timezone: 'Asia/Shanghai',
    autonomy: () => 'auto',
  });
  const cards = new CardService({ store, logger, now: () => NOW });
  const ctx = { store, tools, logger, tasks: { pump: () => {} }, taskEngine: () => 'dsh' } as unknown as AppContext;
  return { store, scope, cards, ctx };
}

/** 一张带「批量排提醒」主按钮 + 「先不用」次按钮的聊天卡（批量项都是白名单内的 reminder_create）。 */
function batchCard(): CardInput {
  return {
    topic: 'property.bill',
    tag: { period: 'tonight', label: '今晚', icon: 'wallet' },
    tone: 'blue',
    headline: '这周要交的三笔钱',
    blocks: [
      {
        type: 'rows',
        rows: [
          { label: '物业', text: '1200 元，周五前' },
          { label: '宽带', text: '99 元，明天' },
        ],
      },
    ],
    actions: [
      {
        label: '帮我排成提醒',
        style: 'primary',
        do: {
          kind: 'batch',
          items: [
            { kind: 'tool', name: 'reminder_create', args: { title: '交物业费 1200 元', due: '2026-10-11 09:00' } },
            { kind: 'tool', name: 'reminder_create', args: { title: '续宽带 99 元', due: '2026-10-10 20:00' } },
            { kind: 'tool', name: 'reminder_create', args: { title: '车保养 480 元', due: '2026-10-12 09:00' } },
            { kind: 'tool', name: 'reminder_create', args: { title: '孩子学费 3000 元', due: '2026-10-13 15:00' } },
          ],
        },
      },
      { label: '先不用', style: 'secondary', do: { kind: 'dismiss', mute: 'topic' } },
    ],
    evidence: [{ label: '本月账单', ref: { kind: 'txn', id: 'txn_abc123' } }],
    priority: 0.8,
  };
}

describe('卡片端到端（出卡→列表→batch→撤销→幂等）', () => {
  it('出卡后 Today/聊天能拉到，点批量按钮真建提醒并收撤销，重复点不重执行', async () => {
    const { store, scope, cards, ctx } = setup();

    // 1) 出卡
    const present = cards.present(scope, batchCard(), { surface: 'chat', engineId: 'dsh', conversationId: null });
    expect(present.ok).toBe(true);
    if (!present.ok) return;
    const card = present.card;
    expect(card.id.startsWith('crd_')).toBe(true);
    expect(store.reminders.list(scope)).toHaveLength(0);

    // 2) 列表能拉回
    expect(cards.list(scope, 'chat', 10).map((c) => c.id)).toContain(card.id);

    // 3) 点第 0 个按钮（batch，四条 reminder_create）
    const dispatcher = new ActionDispatcher(ctx);
    const r = await dispatcher.run(scope, 'tok_test', card, 0);
    expect(r.ok).toBe(true);
    expect(r.result).toContain('已排好 4 条');
    expect(r.undo).toHaveLength(4);
    expect(store.reminders.list(scope)).toHaveLength(4);

    // 卡状态回写 done，result 落库
    const done = store.cards.get(scope, card.id);
    if (!done) throw new Error('卡片应已落库');
    expect(done.status).toBe('done');
    expect(done.result).toContain('已排好 4 条');

    // 4) 幂等：路由重新取到的是 done 卡，再点同一按钮只回上次结果，绝不重执行
    const again = await dispatcher.run(scope, 'tok_test', done, 0);
    expect(again.result).toContain('已排好 4 条');
    expect(store.reminders.list(scope)).toHaveLength(4);

    // 5) 撤销：四条 reminder 的管家日志逐条 undo，提醒清空
    if (!r.undo) throw new Error('批量按钮应返回可撤销项');
    for (const id of r.undo) expect(undoJournalEntry(store, scope, id).ok).toBe(true);
    expect(store.reminders.list(scope)).toHaveLength(0);
  });

  it('按钮回写给主人的 result 文字会净化掉内部编号（SPEC §11：给主人看的文字必净化）', async () => {
    const { store, scope, cards, ctx } = setup();
    // 单 tool 卡：memory_save 的执行回写带（mem_xxx）（`已记住：…（${memory.id}）`），
    // present 路径的 sanitizeCard 只管递交的卡片文字，管不到按钮点下去后工具新产生的 result——靠 runDo 出口净化。
    const input: CardInput = {
      topic: 'kid.school-fee',
      tag: { period: 'week', label: '本周', icon: 'wallet' },
      tone: 'blue',
      headline: '研学费这周要交',
      blocks: [{ type: 'note', text: '3000 元，10 月 13 日前' }],
      actions: [
        {
          label: '记住这件事',
          style: 'primary',
          do: { kind: 'tool', name: 'memory_save', args: { content: '交研学费 3000 元，10 月 13 日前' } },
        },
        { label: '先不用', style: 'secondary', do: { kind: 'dismiss', mute: 'topic' } },
      ],
      evidence: [{ label: '学校通知', ref: { kind: 'memory', id: 'mem_deadbeef1234' } }],
      priority: 0.7,
    };
    const present = cards.present(scope, input, { surface: 'today', engineId: 'dsh', conversationId: null });
    expect(present.ok).toBe(true);
    if (!present.ok) return;

    const dispatcher = new ActionDispatcher(ctx);
    const r = await dispatcher.run(scope, 'tok_test', present.card, 0);
    expect(r.ok).toBe(true);
    // 记忆内容保留，内部编号被删干净；落库的 card.result 也应是净化后的文字
    expect(r.result).toContain('交研学费');
    expect(r.result).not.toMatch(/\[?（?(?:mat|rem|mem|jnl|tsk)_[0-9a-f]{8,}\]?）?/);
    expect(r.undo && r.undo.length).toBe(1);
    const done = store.cards.get(scope, present.card.id);
    if (!done) throw new Error('卡片应已落库');
    expect(done.result).not.toMatch(/mem_[0-9a-f]{8,}/);
  });

  it('非白名单工具做成按钮会被拒（硬限制操作永不进按钮）', async () => {
    const { scope, ctx } = setup();
    const dispatcher = new ActionDispatcher(ctx);
    // 手工构造一个不在白名单里的 tool 动作，验证 runDo 的二次拦截
    const bad = await dispatcher.runDo({ name: 'notify_owner', args: {} }, scope, 'card:manual:0');
    expect(bad.ok).toBe(false);
    expect(bad.text).toContain('不允许');
  });
});
