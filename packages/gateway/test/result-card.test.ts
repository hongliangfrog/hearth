/**
 * Property 3（需求 11.4）：结果卡里的每一条"已办"都必须能在审计里对上号。
 * 没装 fast-check，用带种子的伪随机生成"工具调用 × 审计记录"的组合，多轮覆盖。
 */
import { describe, expect, it } from 'vitest';
import type { ActionCard } from '@hearth/engine';
import {
  composeResultCard,
  friendlyTool,
  isEmptyCard,
  notificationActions,
  reconcile,
} from '../src/result-card.js';
import type { AuditedCall, ResultCard, TurnToolCall } from '../src/result-card.js';

/* ---------------------------------------------------------------- 测试脚手架 */

const TOOLS = ['reminder_create', 'memory_save', 'matter_create', 'family_remind'] as const;
const KINDS: Array<ActionCard['kind']> = ['reminder', 'memory', 'matter', 'pending', 'decision'];
const FAIL_REASONS = ['参数不对', '模型超时', '家里设备没响应'];

/** 线性同余伪随机：同一个种子永远给同一批用例，失败可复现。 */
function rng(seed: number): () => number {
  let s = (seed * 2654435761) >>> 0;
  return () => {
    s = (s * 1664525 + 1013904223) >>> 0;
    return s / 0x1_0000_0000;
  };
}

function pick<T>(r: () => number, xs: readonly T[]): T {
  return xs[Math.floor(r() * xs.length)]!;
}

function card(r: () => number, tool: string, i: number): ActionCard {
  const kind = pick(r, KINDS);
  const c: ActionCard = { kind, title: `${friendlyTool(tool)}第${i}件`, subtitle: '副标题' };
  if (kind === 'pending') c.pendingId = `pnd_${i}`;
  if (kind === 'reminder') c.undo = `jrn_${i}`;
  return c;
}

/**
 * 造一轮：随机的工具调用 + 随机的审计记录。
 * dropAudit 用来模拟"引擎声称做了，但审计里没有对应记录"（丢一部分审计）。
 */
function randomTurn(
  seed: number,
  dropAudit: number,
): { calls: TurnToolCall[]; audited: AuditedCall[] } {
  const r = rng(seed);
  const n = 1 + Math.floor(r() * 9);
  const calls: TurnToolCall[] = [];
  const audited: AuditedCall[] = [];
  for (let i = 0; i < n; i++) {
    const tool = pick(r, TOOLS);
    const ok = r() < 0.75;
    const c: TurnToolCall = { callId: `call_${i}`, tool, ok };
    if (r() < 0.9) c.card = card(r, tool, i);
    if (!ok) c.summary = pick(r, FAIL_REASONS);
    calls.push(c);
    audited.push({ tool, decision: ok ? 'ok' : pick(r, ['error', 'confirm', 'denied']) });
  }
  // 按 dropAudit 的比例抹掉审计记录（保留顺序，可复现）
  const kept = audited.filter(() => r() >= dropAudit);
  return { calls, audited: kept };
}

const countBy = (xs: Array<{ tool?: string }>): Map<string, number> => {
  const m = new Map<string, number>();
  for (const x of xs) if (x.tool) m.set(x.tool, (m.get(x.tool) ?? 0) + 1);
  return m;
};

/* ---------------------------------------------------------------- Property 3 */

describe('Property 3：结果卡与审计一致（需求 11.4）', () => {
  it('任意组合下，卡里留下的已办项都能找到对应条数的成功审计', () => {
    for (let seed = 1; seed <= 300; seed++) {
      for (const drop of [0, 0.3, 0.7]) {
        const { calls, audited } = randomTurn(seed, drop);
        const cardOut = reconcile(composeResultCard(calls), audited);
        const okCount = countBy(audited.filter((a) => a.decision === 'ok'));
        const doneCount = countBy(cardOut.done);
        for (const [tool, n] of doneCount) {
          expect((okCount.get(tool) ?? 0) >= n, `seed=${seed} drop=${drop} tool=${tool}`).toBe(true);
        }
        // 留下的每一项都必须带 tool 字段（不带 tool 的项无法证明，必须被剔除）
        for (const d of cardOut.done) expect(d.tool).toBeTruthy();
      }
    }
  });

  it('审计齐全时一项都不会被剔除（诚实的引擎不会被冤枉）', () => {
    for (let seed = 1; seed <= 120; seed++) {
      const { calls, audited } = randomTurn(seed, 0);
      const composed = composeResultCard(calls);
      const out = reconcile(composed, audited);
      expect(out.done).toHaveLength(composed.done.length);
      expect(out.done.map((d) => d.title)).toEqual(composed.done.map((d) => d.title));
    }
  });

  it('同一工具成功 n 次只能证明 n 项，多出来的声称会被剔除并记入 issues', () => {
    const mk = (want: number): ResultCard => ({
      v: 1,
      done: Array.from({ length: 3 }, (_, i) => ({
        kind: 'reminder' as const,
        title: `提醒 ${i}`,
        tool: 'reminder_create',
        callId: `c${i}`,
      })).slice(0, want),
      decide: [],
      next: [],
      issues: [],
    });
    for (const n of [0, 1, 2, 3]) {
      const audited = Array.from({ length: n }, () => ({ tool: 'reminder_create', decision: 'ok' }));
      const out = reconcile(mk(3), audited);
      expect(out.done).toHaveLength(n);
      expect(out.issues).toHaveLength(3 - n);
      for (const msg of out.issues) expect(msg).toContain('已不计入已办');
    }
  });

  it('引擎给的概括（没有 tool 字段）不能证明，一律剔除', () => {
    const out = reconcile(
      { v: 1, done: [{ kind: 'matter', title: '已经帮你办好' }], decide: [], next: [], issues: [] },
      [{ tool: 'matter_create', decision: 'ok' }],
    );
    expect(out.done).toHaveLength(0);
    expect(out.issues.join('')).toContain('已经帮你办好');
  });

  it('失败的工具调用进 issues，绝不进已办', () => {
    const calls: TurnToolCall[] = [
      { callId: 'c1', tool: 'reminder_create', ok: false, summary: '时间看不懂' },
      { callId: 'c2', tool: 'memory_save', ok: true, card: { kind: 'memory', title: '记住了' } },
      { callId: 'c3', tool: 'matter_create', ok: false },
    ];
    const composed = composeResultCard(calls);
    expect(composed.done.map((d) => d.title)).toEqual(['记住了']);
    expect(composed.issues).toContain('建提醒没有成功：时间看不懂');
    expect(composed.issues).toContain('交给管家跟进没有成功');
    const out = reconcile(composed, [{ tool: 'memory_save', decision: 'ok' }]);
    expect(out.done).toHaveLength(1);
    expect(out.issues).toHaveLength(2);
  });

  it('待确认与要你拍板进"等你决定"，不算已办', () => {
    const composed = composeResultCard([
      { callId: 'c1', tool: 'reminder_create', ok: true, card: { kind: 'pending', title: '要发出去吗', pendingId: 'pnd_1' } },
      { callId: 'c2', tool: 'matter_decide', ok: true, card: { kind: 'decision', title: '选哪家保险' } },
    ]);
    expect(composed.done).toHaveLength(0);
    expect(composed.decide).toHaveLength(2);
    expect(composed.decide[0]!.pendingId).toBe('pnd_1');
  });

  it('提醒会顺手生成一条"下一步"', () => {
    const composed = composeResultCard([
      { callId: 'c1', tool: 'reminder_create', ok: true, card: { kind: 'reminder', title: '交物业费', subtitle: '10 月 9 日 09:00' } },
    ]);
    expect(composed.next).toEqual([{ text: '10 月 9 日 09:00 会提醒你：交物业费' }]);
  });
});

describe('空卡与通知按钮', () => {
  it('四块全空才算空卡；只有 issues 也不算空（要如实说明）', () => {
    expect(isEmptyCard({ v: 1, done: [], decide: [], next: [], issues: [] })).toBe(true);
    expect(isEmptyCard({ v: 1, done: [], decide: [], next: [], issues: ['没做成'] })).toBe(false);
    expect(isEmptyCard(reconcile({ v: 1, done: [{ kind: 'matter', title: '谎报' }], decide: [], next: [], issues: [] }, []))).toBe(false);
  });

  it('issues 去重：同一句剔除说明不会重复刷屏', () => {
    const out = reconcile(
      {
        v: 1,
        done: [
          { kind: 'matter', title: '谎报', tool: 'matter_create' },
          { kind: 'matter', title: '谎报', tool: 'matter_create' },
        ],
        decide: [],
        next: [],
        issues: [],
      },
      [],
    );
    expect(out.done).toHaveLength(0);
    expect(out.issues).toHaveLength(1);
  });

  it('通知按钮：有选项用选项（最多 3 个、截短），否则"确认 / 不用"', () => {
    expect(notificationActions({ title: 't', options: ['便宜的', '快一点的', '第三个', '第四个'] })).toEqual([
      '便宜的',
      '快一点的',
      '第三个',
    ]);
    expect(notificationActions({ title: 't', options: ['一个很长很长很长很长很长很长的选项文案'] })).toEqual([
      '一个很长很长很长很长很长',
    ]);
    expect(notificationActions({ title: 't', pendingId: 'pnd_1' })).toEqual(['确认', '不用']);
    expect(notificationActions({ title: 't' })).toEqual([]);
  });

  it('友好名只给主人看得懂的说法，认不出就原样返回', () => {
    expect(friendlyTool('reminder_create')).toBe('建提醒');
    expect(friendlyTool('some_future_tool')).toBe('some_future_tool');
  });
});
