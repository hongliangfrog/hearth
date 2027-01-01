/** 懂我的管家：主动发现、复盘、用户模型（需求 26、28、29；Property 13、14）。 */
import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import {
  Discovery,
  Reviewer,
  TraitMiner,
  detectCalendar,
  detectPromises,
  detectStalled,
  detectSubscriptions,
  extractJson,
  normMerchant,
  numbersBacked,
  relevantTraits,
  templateReview,
  toCandidate,
} from '../src/index.js';
import type { Snapshot } from '../src/index.js';

const DAY = 86_400_000;
const NOW = new Date('2026-10-20T02:00:00Z');

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  return { store, scope: { householdId: household.id, memberId: owner.id } };
}

function snap(over: Partial<Snapshot> = {}): Snapshot {
  return { now: NOW, timezone: 'Asia/Shanghai', txns: [], matters: [], lastEventAt: {}, events: [], profile: [], budgets: [], texts: [], ...over };
}

describe('extractJson', () => {
  it('容忍代码块与前后文字，取第一个合法 JSON', () => {
    expect(extractJson('好的：\n```json\n{"a":[1,{"b":"}"}]}\n```\n以上')).toEqual({ a: [1, { b: '}' }] });
    expect(extractJson('[]')).toEqual([]);
    expect(extractJson('没有 JSON')).toBeUndefined();
    expect(extractJson('{坏的} 然后 {"ok":true}')).toEqual({ ok: true });
  });
});

describe('检测器', () => {
  it('订阅：同商户同金额每月一次、下次扣款在 7 天内', () => {
    const txns = [-80, -50, -20].map((d, i) => ({
      id: `txn_${String(i).padStart(32, '0')}`,
      direction: 'out' as const,
      amount: 25,
      merchant: '爱奇艺（北京）',
      category: '娱乐',
      cardTail: null,
      occurredAt: new Date(NOW.getTime() + d * DAY + (i === 0 ? 0 : 0)).toISOString(),
    }));
    // 间隔 30 天，最后一次在 20 天前 → 约 10 天后再扣（超出 7 天，不提）
    expect(detectSubscriptions(snap({ txns }))).toHaveLength(0);
    const soon = txns.map((t, i) => ({ ...t, occurredAt: new Date(NOW.getTime() - (85 - i * 30) * DAY).toISOString() }));
    const found = detectSubscriptions(snap({ txns: soon }));
    expect(found).toHaveLength(1);
    expect(found[0]?.kind).toBe('money.subscription');
    expect(found[0]?.subject).toBe('爱奇艺');
    expect(found[0]?.evidence).toHaveLength(3);
  });

  it('商户名归一', () => {
    expect(normMerchant('瑞幸咖啡-望京店')).toBe('瑞幸咖啡');
    expect(normMerchant('某某科技有限公司')).toBe('某某科技');
    expect(normMerchant(null)).toBeNull();
  });

  it('日程冲突：重叠的两件事', () => {
    const at = (h: number) => new Date(NOW.getTime() + h * 3_600_000).toISOString();
    const found = detectCalendar(
      snap({
        events: [
          { eventId: 'a', title: '家长会', location: null, startAt: at(24), endAt: at(26), allDay: false },
          { eventId: 'b', title: '体检', location: null, startAt: at(25), endAt: at(27), allDay: false },
          { eventId: 'c', title: '晚饭', location: null, startAt: at(30), endAt: at(31), allDay: false },
        ],
      }),
    );
    expect(found.filter((c) => c.kind === 'time.conflict')).toHaveLength(1);
  });

  it('临期无下一步与停滞', () => {
    const { store, scope } = setup();
    const { matter: soon } = store.matters.upsert(scope, {
      kind: 'todo',
      title: '交物业费',
      fields: {},
      ledger: { deadlineAt: new Date(NOW.getTime() + 2 * DAY).toISOString() },
    });
    const { matter: old } = store.matters.upsert(scope, { kind: 'todo', title: '修热水器', fields: {} });
    const stale = { ...old, updatedAt: new Date(NOW.getTime() - 20 * DAY).toISOString() };
    const found = detectStalled(snap({ matters: [soon, stale] }));
    expect(found.map((c) => c.kind).sort()).toEqual(['matter.deadline_no_progress', 'matter.stalled']);
  });

  it('承诺未入账：截图里“我明天发你”', () => {
    const found = detectPromises(
      snap({ texts: [{ ref: 'mdi_' + '1'.repeat(32), text: '老王：报价单呢？\n我：我明天发你报价单', at: NOW.toISOString() }] }),
    );
    expect(found).toHaveLength(1);
    expect(found[0]?.kind).toBe('promise.unlogged');
  });
});

describe('Discovery', () => {
  it('同一指纹 30 天内只提一次；分数够高才单独推送；反馈调整权重', () => {
    const { store, scope } = setup();
    const delivered: string[] = [];
    store.matters.upsert(scope, {
      kind: 'todo',
      title: '交物业费',
      fields: {},
      ledger: { deadlineAt: new Date(NOW.getTime() + 1 * DAY).toISOString() },
    });
    const d = new Discovery({ store, timezone: 'Asia/Shanghai', now: () => NOW, deliver: (_s, i) => delivered.push(i.title) });
    const first = d.detect(scope);
    expect(first.length).toBeGreaterThan(0);
    expect(d.detect(scope)).toHaveLength(0);
    expect(delivered.length).toBeGreaterThan(0);
    const i = first[0]!;
    for (let k = 0; k < 6; k++) d.feedback(scope, i.id, 'useless');
    expect(store.insights.weight(scope, i.kind)).toBeLessThan(1);
  });

  it('模型巡检：证据不在快照里的一律丢弃（Property 13）', () => {
    const ids = new Set(['mat_' + 'a'.repeat(32)]);
    expect(
      toCandidate({ kind: 'money.x', title: '一件事', evidence: ['mat_' + 'b'.repeat(32)], actions: [] }, ids),
    ).toBeUndefined();
    const ok = toCandidate({ kind: 'money.x', title: '一件事', evidence: ['mat_' + 'a'.repeat(32)], confidence: 1, impact: 1, urgency: 1 }, ids);
    expect(ok?.confidence).toBeCloseTo(0.7);
    expect(ok?.actions).toHaveLength(1);
    expect(toCandidate({ kind: 'BAD KIND', title: 'x', evidence: ['mat_' + 'a'.repeat(32)] }, ids)).toBeUndefined();
  });

  it('模型巡检端到端：用假模型', async () => {
    const { store, scope } = setup();
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '给妈妈买降压药', fields: {} });
    const d = new Discovery({
      store,
      timezone: 'Asia/Shanghai',
      now: () => NOW,
      complete: async () =>
        JSON.stringify([
          { kind: 'family.health', subject: '妈妈的药', title: '妈妈的降压药可能快吃完了', evidence: [matter.id], impact: 0.9, urgency: 0.9, confidence: 0.9, actions: [{ label: '帮我下单', delegate: '帮我准备降压药的购买链接' }] },
          { kind: 'money.fake', subject: 'x', title: '编造的', evidence: ['txn_' + '9'.repeat(32)] },
        ]),
    });
    const found = await d.patrol(scope, AbortSignal.timeout(5000));
    expect(found.map((i) => i.title)).toEqual(['妈妈的降压药可能快吃完了']);
  });
});

describe('Reviewer', () => {
  it('数字核对：文中金额与件数必须来自统计', () => {
    expect(numbersBacked('本周支出 ¥1,280，办完 3 件', [1280, 3])).toBe(true);
    expect(numbersBacked('本周支出 ¥9,999', [1280])).toBe(false);
    expect(numbersBacked('办完 4 件', [3])).toBe(false);
    expect(numbersBacked('10 月 20 日 21:30 的安排', [])).toBe(true);
  });

  it('没有新内容不生成；有内容时生成且同一周期只一份；模型编数字时退回模板', async () => {
    const { store, scope } = setup();
    const r = new Reviewer({ store, timezone: 'Asia/Shanghai', now: () => NOW });
    expect(await r.periodic(scope, 'daily', AbortSignal.timeout(1000))).toBeUndefined();

    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '交研学费', fields: {} });
    store.matters.setStatus(scope, matter.id, 'done');
    const lying = new Reviewer({
      store,
      timezone: 'Asia/Shanghai',
      now: () => new Date(),
      complete: async () => JSON.stringify({ body: '今天办完 99 件事，花了 ¥88,888', next: [] }),
    });
    const rev = await lying.periodic(scope, 'daily', AbortSignal.timeout(1000));
    expect(rev).toBeDefined();
    expect(rev?.body).toContain('办完 1 件');
    expect(rev?.body).not.toContain('88,888');
    expect(await lying.periodic(scope, 'daily', AbortSignal.timeout(1000))).toBeUndefined();
  });

  it('模板复盘', () => {
    const t = templateReview('weekly', {
      period: '2026-10-13~2026-10-19',
      from: '',
      to: '',
      done: [{ id: 'm1', title: '续车险' }],
      open: [{ id: 'm2', title: '换护照', deadline: '2026-11-01' }],
      decide: [{ id: 'm3', title: '选兴趣班' }],
      spentOut: 3280,
      spentIn: 0,
      topCategories: [{ category: '保险', amount: 3280 }],
      autoActions: 5,
      insightsOpen: [],
      tomorrow: [],
    });
    expect(t.body).toContain('办完 1 件');
    expect(t.body).toContain('选兴趣班');
    expect(t.actions.map((a) => a.label)).toEqual(['去决定', '推进一件']);
  });
});

describe('用户模型', () => {
  it('推断不覆盖确认；否认后不再推断；把握高时请主人确认', async () => {
    const { store, scope } = setup();
    store.traits.upsert(scope, { kind: 'preference', key: '订酒店', value: '离地铁近', confidence: 1, status: 'confirmed' });
    const rejected = store.traits.upsert(scope, { kind: 'routine', key: '起床时间', value: '6:30', confidence: 0.5 });
    store.traits.setStatus(scope, rejected.id, 'rejected');
    store.memories.save(scope, { content: '主人说周末不安排工作，周三晚上接孩子，订酒店喜欢离地铁近' });
    const miner = new TraitMiner({
      store,
      timezone: 'Asia/Shanghai',
      now: () => NOW,
      complete: async () =>
        JSON.stringify([
          { kind: 'preference', key: '订酒店', value: '最便宜的', confidence: 0.9 },
          { kind: 'routine', key: '起床时间', value: '7:00', confidence: 0.9 },
          { kind: 'routine', key: '接孩子', value: '周三晚上接孩子', confidence: 0.85, evidence: '对话' },
        ]),
    });
    const out = await miner.mine(scope, AbortSignal.timeout(1000));
    expect(out.map((t) => t.key)).toEqual(['接孩子']);
    expect(store.traits.find(scope, 'preference', '订酒店')?.value).toBe('离地铁近');
    expect(store.pending.listPending(scope.householdId, scope.memberId).some((p) => p.tool === 'user_model_confirm')).toBe(true);
    expect(relevantTraits(store, scope, '帮我订个酒店', 3)[0]).toContain('订酒店');
  });
});
