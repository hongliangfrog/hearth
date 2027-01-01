/** 懂我的管家的工具与管线（需求 11.2、13.1、25.2、27.2；Property 2、5、11、12）。 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import { z } from 'zod';
import {
  TOOLS,
  ToolExecutor,
  createSearchProvider,
  defineTool,
  jsonSchemaShape,
  requiresDecisionMemo,
  riskOf,
  scrubQuery,
  skillToolName,
} from '../src/index.js';
import type { ToolDef } from '../src/index.js';

function setup(extra: ToolDef[] = []) {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  const exec = new ToolExecutor([...TOOLS, ...extra], {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  const caller = (over: Record<string, unknown> = {}) => ({
    householdId: household.id,
    memberId: owner.id,
    engineId: 'dsh',
    origin: 'user' as const,
    ...over,
  });
  return { store, exec, scope, caller };
}

let runs = 0;
const sendLetter = defineTool({
  name: 'test_send_letter',
  title: '寄信',
  description: '测试用的对外工具',
  domain: 'test',
  risk: 'write',
  external: true,
  reversible: false,
  input: { to: z.string() },
  run: () => {
    runs++;
    return { text: '已寄出' };
  },
});
let localRuns = 0;
const localWrite = defineTool({
  name: 'test_local_write',
  title: '记一笔',
  description: '测试用的本地写工具',
  domain: 'test',
  risk: 'write',
  external: false,
  reversible: true,
  input: { n: z.number() },
  run: () => {
    localRuns++;
    return { text: `ok ${localRuns}` };
  },
});

describe('工具管线', () => {
  it('幂等：同一幂等键只执行一次（Property 2）', async () => {
    const { exec, caller } = setup([localWrite as unknown as ToolDef]);
    localRuns = 0;
    const a = await exec.execute('test_local_write', { n: 1 }, caller({ idempotencyKey: 'cnv1:t1:0' }));
    const b = await exec.execute('test_local_write', { n: 1 }, caller({ idempotencyKey: 'cnv1:t1:0' }));
    expect(localRuns).toBe(1);
    expect(b).toEqual(a);
    await exec.execute('test_local_write', { n: 1 }, caller({ idempotencyKey: 'cnv1:t1:1' }));
    expect(localRuns).toBe(2);
  });

  it('来源降权：外部内容触发的对外动作必须确认（Property 5）', async () => {
    const { exec, caller } = setup([sendLetter as unknown as ToolDef]);
    runs = 0;
    const r = await exec.execute('test_send_letter', { to: 'x' }, caller({ origin: 'untrusted_content' }));
    expect(r.status).toBe('pending_confirmation');
    expect(runs).toBe(0);
  });

  it('决策先于写入：管家自主发起的对外动作，没有决策说明就拒绝（Property 12）', async () => {
    const { exec, caller, store, scope } = setup([sendLetter as unknown as ToolDef]);
    runs = 0;
    const r = await exec.execute('test_send_letter', { to: 'x' }, caller({ origin: 'schedule', conversationId: 'cnv_1' }));
    expect(r.status).toBe('error');
    expect((r as { code: string }).code).toBe('decision_memo_required');
    store.memos.create(scope, { conversationId: 'cnv_1', memo: { goal: 'g' } });
    const r2 = await exec.execute('test_send_letter', { to: 'x' }, caller({ origin: 'schedule', conversationId: 'cnv_1' }));
    expect(r2.status).not.toBe('error');
    expect(requiresDecisionMemo({ name: 'device_alarm_set', risk: 'write', external: false, reversible: true })).toBe(false);
    expect(requiresDecisionMemo({ name: 'device_draft_sms', risk: 'write', external: true, reversible: true })).toBe(true);
  });
});

describe('懂我的工具', () => {
  it('user_model_learn：主人说的立即确认；推断的高把握生成待确认', async () => {
    const { exec, caller, store, scope } = setup();
    const a = await exec.execute(
      'user_model_learn',
      { kind: 'preference', key: '订酒店', value: '离地铁近', stated: true },
      caller(),
    );
    expect(a.status).toBe('ok');
    expect(store.traits.find(scope, 'preference', '订酒店')?.status).toBe('confirmed');
    await exec.execute(
      'user_model_learn',
      { kind: 'decision_style', key: '价格敏感度', value: '倾向最便宜', stated: false, confidence: 0.85, evidence: '三次都选最便宜' },
      caller(),
    );
    expect(store.pending.listPending(scope.householdId, scope.memberId).some((p) => p.tool === 'user_model_confirm')).toBe(true);
    const read = await exec.execute('user_model_read', { about: '酒店' }, caller());
    expect((read as { result: { text: string } }).result.text).toContain('离地铁近');
  });

  it('decision_memo：来源核不到的事实降为假设（Property 13）', async () => {
    const { exec, caller, store, scope } = setup();
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '续车险', fields: {} });
    const r = await exec.execute(
      'decision_memo',
      {
        goal: '续车险选哪家',
        options: [
          { id: 'A', title: '原保险公司', pros: ['省事'], cons: [] },
          { id: 'B', title: '换一家', pros: ['便宜 300'], cons: ['要重新验车'] },
        ],
        recommend: 'A',
        why: '差价不大，省事',
        facts: [
          { text: '去年保费 3280', source: matter.id },
          { text: '编造的数字', source: 'txn_' + '0'.repeat(32) },
          { text: '官网报价', source: 'https://example.com/quote' },
        ],
        next: ['请主人选'],
        matterId: matter.id,
      },
      caller({ conversationId: 'cnv_x' }),
    );
    expect(r.status).toBe('ok');
    const memo = store.memos.recent(scope, 1)[0]!.memo as { facts: unknown[]; assumptions: string[] };
    expect(memo.facts).toHaveLength(2);
    expect(memo.assumptions.some((a) => a.includes('编造的数字'))).toBe(true);
    expect(store.memos.hasRecentInConversation(scope, 'cnv_x', 60_000)).toBe(true);
  });

  it('insight_raise：没有可核实证据不提；同一指纹不重复', async () => {
    const { exec, caller, store, scope } = setup();
    const bad = await exec.execute(
      'insight_raise',
      { kind: 'money.sub', subject: 'x', title: '编造的发现', evidence: [{ ref: 'mat_' + 'f'.repeat(32) }], impact: 1, urgency: 1, confidence: 1, actions: [{ label: '看看' }] },
      caller(),
    );
    expect((bad as { result: { text: string } }).result.text).toContain('没有可以核实的证据');
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: '换护照', fields: {} });
    const args = { kind: 'doc.expiring', subject: '护照', title: '护照下月到期', evidence: [{ ref: matter.id }], impact: 0.8, urgency: 0.8, confidence: 0.9, actions: [{ label: '交给管家', delegate: '帮我办护照' }] };
    await exec.execute('insight_raise', args, caller());
    const again = await exec.execute('insight_raise', args, caller());
    expect((again as { result: { text: string } }).result.text).toContain('已经提过');
    expect(store.insights.list(scope)).toHaveLength(1);
  });

  it('web_search：未配置时如实报错；配置后结果包成资料；搜索词去掉证件号', async () => {
    const { exec, caller } = setup();
    const r = await exec.execute('web_search', { query: '物业费 标准' }, caller());
    expect(r.status).toBe('error');
    let seenQuery = '';
    exec.setServices({
      search: async (q) => {
        seenQuery = q;
        return [{ title: 't', url: 'https://a.com', snippet: 's' }];
      },
    });
    const ok = await exec.execute('web_search', { query: '身份证 110101199001011234 补办' }, caller());
    expect((ok as { result: { text: string } }).result.text).toContain('<资料');
    expect(seenQuery).not.toContain('110101199001011234');
    expect(scrubQuery('手机 13812345678 套餐')).toBe('手机 套餐');
  });

  it('搜索提供方：SearXNG 去重与截断', async () => {
    const fake = (async () =>
      new Response(
        JSON.stringify({
          results: [
            { title: 'A', url: 'https://a.com', content: 'x'.repeat(1000) },
            { title: 'A2', url: 'https://a.com', content: 'dup' },
            { title: 'B', url: 'ftp://b', content: 'bad' },
          ],
        }),
        { status: 200 },
      )) as unknown as typeof fetch;
    const hits = await createSearchProvider({ provider: 'searxng', baseUrl: 'https://s.local' }, fake)('q', 5);
    expect(hits).toHaveLength(1);
    expect(hits[0]!.snippet.length).toBeLessThanOrEqual(400);
  });
});

describe('技能网关', () => {
  it('效果 → 风险：钱和对外一律需要确认；未声明按最严格（Property 11 相关）', () => {
    expect(riskOf(['read']).risk).toBe('read');
    expect(riskOf(['local'])).toMatchObject({ risk: 'write', external: false, reversible: true });
    expect(riskOf(['external', 'others'])).toMatchObject({ external: true });
    expect(riskOf(['money'])).toMatchObject({ domain: 'money', reversible: false });
    expect(riskOf(['irreversible']).risk).toBe('destructive');
  });

  it('工具名合法且带技能前缀；JSON Schema → 形状', () => {
    expect(skillToolName('home-assistant', 'HassTurnOn')).toBe('skill_home_assistant__HassTurnOn');
    const shape = jsonSchemaShape({ type: 'object', properties: { to: { type: 'string' }, n: { type: 'number' } }, required: ['to'] });
    const s = z.object(shape).strict();
    expect(s.safeParse({ to: 'a' }).success).toBe(true);
    expect(s.safeParse({ n: 1 }).success).toBe(false);
    expect(s.safeParse({ to: 'a', extra: 1 }).success).toBe(false);
  });
});
