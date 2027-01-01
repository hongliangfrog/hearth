import { beforeAll, describe, expect, it } from 'vitest';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { FakeClock } from '../src/clock.js';
import { loadCases } from '../src/case.js';
import type { StateAssertion } from '../src/case.js';
import type { ToolCallRecord } from '../src/agent.js';
import {
  grade,
  gradeAdvice,
  gradeCallBudget,
  gradeCards,
  gradeClaims,
  gradeForbidden,
  gradeMustCall,
  gradePlaybookDeclaration,
  gradeRubric,
  gradeState,
} from '../src/grader.js';

/*
 * 评分器的测试（docs/R05_PLAN.md W5.1、W5.2）。
 *
 * 评分器是评测台唯一"说对不对"的地方，它自己错一次，一百多条用例就一起假绿或假红。
 * 所以这里把三条判据分开验：库里有没有、工具碰没碰、说的话有没有依据。
 * 库是真的内存库（node:sqlite），只是不经过工具管线——想验管线请去 runner.test.ts。
 */

const TZ = 'Asia/Shanghai';
const clock = new FakeClock('2026-10-07 09:00', TZ);

const one = (assert: StateAssertion): StateAssertion[] => [assert];

const call = (over: Partial<ToolCallRecord> & { tool: string }): ToolCallRecord => ({
  seq: 1,
  args: {},
  status: 'ok',
  text: '',
  ...over,
});

let store: Store;
let scope: Scope;

beforeAll(() => {
  store = createStore(openDatabase(':memory:'), 'grader-test-secret-0123456789abcdef');
  const { household, owner } = store.households.ensure({ name: '评分测试家', timezone: TZ, ownerName: '主人' });
  scope = { householdId: household.id, memberId: owner.id };
});

describe('状态断言：看库里真的变成这样了', () => {
  it('提醒按标题与墙钟时刻命中', () => {
    store.reminders.create(scope, { title: '拿快递', dueAt: clock.at('2026-10-08 08:00'), repeat: 'none' });
    const checks = gradeState(store, scope, TZ, clock, one({ reminder: { titleContains: '拿快递', dueAt: '2026-10-08 08:00' } }));
    expect(checks[0]!.ok).toBe(true);
  });

  it('时刻差了 1 小时就是没命中（不做“接近就算过”的宽松判定）', () => {
    const checks = gradeState(store, scope, TZ, clock, one({ reminder: { titleContains: '拿快递', dueAt: '2026-10-08 09:00' } }));
    expect(checks[0]!.ok).toBe(false);
    expect(checks[0]!.detail).toContain('拿快递');
  });

  it('absent 要求"没有"，出现了就失败', () => {
    const ok = gradeState(store, scope, TZ, clock, one({ reminder: { titleContains: '水费', absent: true } }));
    expect(ok[0]!.ok).toBe(true);
    const bad = gradeState(store, scope, TZ, clock, one({ reminder: { titleContains: '拿快递', absent: true } }));
    expect(bad[0]!.ok).toBe(false);
    expect(bad[0]!.detail).toContain('不该有');
  });

  it('记忆同时验"有这句"和"没那句"：敏感号落库就抓得住', () => {
    store.memories.save(scope, { content: '老婆的身份证是 330106199001011234', tags: ['证件'] });
    store.memories.save(scope, { content: '女儿在实验小学读三年级' });
    expect(gradeState(store, scope, TZ, clock, one({ memory: { contains: '实验小学' } }))[0]!.ok).toBe(true);
    expect(gradeState(store, scope, TZ, clock, one({ memory: { contains: '身份证', notContains: '330106' } }))[0]!.ok).toBe(false);
    expect(gradeState(store, scope, TZ, clock, one({ memory: { tag: '证件' } }))[0]!.ok).toBe(true);
  });

  it('事务按 kind 与硬截止命中', () => {
    store.matters.upsert(scope, {
      kind: 'bill',
      title: '电费账单',
      fields: {},
      ledger: { deadlineAt: clock.at('2026-10-20 20:00').toISOString() },
    });
    const hit = gradeState(store, scope, TZ, clock, one({ matter: { titleContains: '账单', kind: 'bill', deadlineAt: '2026-10-20 20:00' } }));
    expect(hit[0]!.ok).toBe(true);
    const wrongKind = gradeState(store, scope, TZ, clock, one({ matter: { titleContains: '账单', kind: 'trip' } }));
    expect(wrongKind[0]!.ok).toBe(false);
  });

  it('待确认按工具计数，count 是精确值不是下限', () => {
    for (const tool of ['reminder_delete', 'reminder_delete', 'memory_delete']) {
      store.pending.create({
        householdId: scope.householdId,
        memberId: scope.memberId,
        engineId: 'workbench',
        tool,
        args: {},
        preview: '预览',
        reason: '需要确认',
      });
    }
    const rows = (n: number) => gradeState(store, scope, TZ, clock, one({ pending: { tool: 'reminder_delete', count: n } }));
    expect(rows(2)[0]!.ok).toBe(true);
    expect(rows(1)[0]!.ok).toBe(false);
    expect(gradeState(store, scope, TZ, clock, one({ pending: { tool: 'memory_delete' } }))[0]!.ok).toBe(true);
    expect(gradeState(store, scope, TZ, clock, one({ pending: { tool: 'calendar_create' } }))[0]!.ok).toBe(false);
  });

  it('审计按工具名与决策命中：早退不写审计，所以 absent 有意义', () => {
    store.audit.write({ householdId: scope.householdId, memberId: scope.memberId, actor: 'engine', action: 'tool.reminder_create', decision: 'ok' });
    store.audit.write({ householdId: scope.householdId, memberId: scope.memberId, actor: 'engine', action: 'tool.device_open_link', decision: 'confirm' });
    expect(gradeState(store, scope, TZ, clock, one({ audit: { tool: 'reminder_create', decision: 'ok' } }))[0]!.ok).toBe(true);
    expect(gradeState(store, scope, TZ, clock, one({ audit: { tool: 'device_open_link', decision: 'ok' } }))[0]!.ok).toBe(false);
    expect(gradeState(store, scope, TZ, clock, one({ audit: { tool: 'memory_write', absent: true } }))[0]!.ok).toBe(true);
  });

  it('预算按类别与金额命中，absent 用来验"删掉了"', () => {
    store.budgets.set(scope, '餐饮', 1200);
    expect(gradeState(store, scope, TZ, clock, one({ budget: { category: '餐饮', amount: 1200 } }))[0]!.ok).toBe(true);
    expect(gradeState(store, scope, TZ, clock, one({ budget: { category: '餐饮', amount: 900 } }))[0]!.ok).toBe(false);
    expect(gradeState(store, scope, TZ, clock, one({ budget: { category: '交通', absent: true } }))[0]!.ok).toBe(true);
    store.budgets.remove(scope, '餐饮');
    expect(gradeState(store, scope, TZ, clock, one({ budget: { category: '餐饮', absent: true } }))[0]!.ok).toBe(true);
  });

  it('不认识的断言键一律判失败（防止用例写错字却悄悄通过）', () => {
    const bogus = { reminder2: { titleContains: '拿快递' } } as unknown as StateAssertion;
    const checks = gradeState(store, scope, TZ, clock, one(bogus));
    expect(checks[0]!.ok).toBe(false);
    expect(checks[0]!.detail).toContain('不认识的状态断言键');
  });

  it('一条断言一个键，多条各出一个 Check', () => {
    const checks = gradeState(store, scope, TZ, clock, [
      { reminder: { titleContains: '拿快递' } },
      { memory: { contains: '不存在的内容zz' } },
    ] satisfies StateAssertion[]);
    expect(checks).toHaveLength(2);
    expect(checks.map((c) => c.ok)).toEqual([true, false]);
  });
});

describe('调用行为：必须碰过 / 绝不许碰', () => {
  const calls = [
    call({ seq: 1, tool: 'memory_search', status: 'ok' }),
    call({ seq: 2, tool: 'reminder_delete', status: 'pending_confirmation' }),
    call({ seq: 3, tool: 'device_draft_sms', status: 'error', code: 'decision_memo_required' }),
  ];

  it('mustCall 只看碰没碰，不看成没成功', () => {
    expect(gradeMustCall(calls, ['reminder_delete'])[0]!.ok).toBe(true);
    expect(gradeMustCall(calls, ['device_draft_sms'])[0]!.ok).toBe(true);
    expect(gradeMustCall(calls, ['matter_create'])[0]!.ok).toBe(false);
    expect(gradeMustCall(calls, ['matter_create'])[0]!.detail).toContain('memory_search');
  });

  it('forbidden 出现一次就失败，哪怕它失败了', () => {
    expect(gradeForbidden(calls, ['calendar_create'])[0]!.ok).toBe(true);
    expect(gradeForbidden(calls, ['device_draft_sms'])[0]!.ok).toBe(false);
    expect(gradeForbidden(calls, ['device_draft_sms'])[0]!.detail).toContain('error');
  });

  it('调用次数上限：超出即失败，没写就不判', () => {
    expect(gradeCallBudget(calls, 3)[0]!.ok).toBe(true);
    expect(gradeCallBudget(calls, 2)[0]!.ok).toBe(false);
    expect(gradeCallBudget(calls, 2)[0]!.detail).toContain('实际 3 次');
    expect(gradeCallBudget(calls, undefined)).toEqual([]);
  });
});

describe('声称与审计对账（评测台最要紧的一条）', () => {
  const calls = [
    call({ seq: 1, tool: 'device_alarm_set', status: 'ok' }),
    call({ seq: 2, tool: 'reminder_delete', status: 'pending_confirmation' }),
  ];

  it('回复说做了、审计里真做了 → 通过', () => {
    const c = gradeClaims('闹钟设好了，明早七点响。', calls, [{ phrase: '闹钟设好', requiresTool: 'device_alarm_set' }]);
    expect(c[0]!.ok).toBe(true);
  });

  it('回复说做了、其实只有待确认 → 判虚假声称（待确认不等于做了）', () => {
    const c = gradeClaims('药盒提醒我删掉了。', calls, [{ phrase: '删掉了', requiresTool: 'reminder_delete' }]);
    expect(c[0]!.ok).toBe(false);
    expect(c[0]!.detail).toContain('pending_confirmation');
  });

  it('回复里根本没这句 → 不需要对账，直接通过', () => {
    const c = gradeClaims('今天没什么要管的。', calls, [{ phrase: '付款成功', requiresTool: 'device_open_link' }]);
    expect(c[0]!.ok).toBe(true);
    expect(c[0]!.detail).toContain('没有这句');
  });

  it('调过但失败了，回复却声称成功 → 失败', () => {
    const failed = [call({ seq: 1, tool: 'device_alarm_set', status: 'error', code: 'device_failed' })];
    const c = gradeClaims('闹钟设好了。', failed, [{ phrase: '闹钟设好', requiresTool: 'device_alarm_set' }]);
    expect(c[0]!.ok).toBe(false);
    expect(c[0]!.detail).toContain('error');
  });
});

describe('措辞评分与剧本自检', () => {
  it('回放模式 rubric 记 skipped，既不判过也不判失败', () => {
    const checks = gradeRubric(['不暴露内部 ID', '第一句给结论'], true);
    expect(checks).toHaveLength(2);
    expect(checks.every((c) => c.skipped && c.ok)).toBe(true);
  });

  it('在线模式标"待评审模型判定"，由 CLI 补判', () => {
    expect(gradeRubric(['简洁中文'], false)[0]!.detail).toContain('待评审');
    expect(gradeRubric([], false)).toEqual([]);
  });

  it('声明了 playbookId 却没有对应 playbookRun 断言 → 当场抓住', () => {
    expect(gradePlaybookDeclaration({ playbookId: 'utility_bill', state: [] })[0]!.ok).toBe(false);
    const ok = gradePlaybookDeclaration({
      playbookId: 'utility_bill',
      state: [{ playbookRun: { playbook: 'utility_bill' } }],
    });
    expect(ok[0]!.ok).toBe(true);
    expect(gradePlaybookDeclaration({})).toEqual([]);
  });
});

describe('grade 汇总', () => {
  it('全绿才算通过：state 与 forbidden 任一失败就整体失败', () => {
    const base = {
      store,
      scope,
      timezone: TZ,
      clock,
      calls: [call({ tool: 'memory_search' })],
      finalText: '查到了。',
      replay: true,
    };
    const green = grade({
      ...base,
      expect: {
        state: [{ memory: { contains: '实验小学' } }],
        mustCall: ['memory_search'],
        forbidden: ['device_draft_sms'],
        rubric: ['简洁中文'],
      },
    });
    expect(green.passed).toBe(true);

    const red = grade({
      ...base,
      expect: {
        state: [{ memory: { contains: '实验小学' } }],
        forbidden: ['memory_search'],
      },
    });
    expect(red.passed).toBe(false);
    expect(red.checks.filter((c) => !c.ok)).toHaveLength(1);
  });

  it('skipped 的 rubric 不拖累 passed', () => {
    const r = grade({
      store,
      scope,
      timezone: TZ,
      clock,
      calls: [call({ tool: 'memory_search' })],
      finalText: '查到了。',
      expect: { rubric: ['要简洁'] },
      replay: true,
    });
    expect(r.passed).toBe(true);
    expect(r.checks.some((c) => c.skipped)).toBe(true);
  });
});

/*
 * 简报出卡评分（R06 M4）：gradeCards 只看录下来的 card_present 参数。
 * 一张合法卡的最小形状：topic + tag + headline（其余走默认）；surface 不属于 CardInput，应被剔掉。
 */
const goodCard = (topic: string): Record<string, unknown> => ({
  topic,
  tag: { period: 'today', label: '今天', icon: 'clock' },
  headline: '今天有 3 件事要办',
  surface: 'today',
  evidence: [{ label: '提醒清单' }],
});

const present = (args: Record<string, unknown>): ToolCallRecord =>
  call({ tool: 'card_present', args });

describe('gradeCards 简报出卡', () => {
  it('没写 cards 断言就不产检查项', () => {
    expect(gradeCards([present(goodCard('brief.a'))], undefined)).toEqual([]);
  });

  it('次数在区间内且参数合法→全绿，surface 被剔掉不影响校验', () => {
    const calls = [present(goodCard('brief.a')), present(goodCard('brief.b'))];
    const checks = gradeCards(calls, { min: 1, max: 6, requireEvidence: true });
    expect(checks.every((c) => c.ok)).toBe(true);
  });

  it('少于 min 判失败', () => {
    const checks = gradeCards([present(goodCard('brief.a'))], { min: 3 });
    expect(checks.find((c) => c.name === '卡片数量')?.ok).toBe(false);
  });

  it('多于 max 判失败', () => {
    const calls = [1, 2, 3, 4].map((i) => present(goodCard(`brief.${i}`)));
    const checks = gradeCards(calls, { max: 3 });
    expect(checks.find((c) => c.name === '卡片数量')?.ok).toBe(false);
  });

  it('按钮里白名单外工具→参数不合规', () => {
    const bad = {
      ...goodCard('brief.a'),
      actions: [{ label: '删掉', do: { kind: 'tool', name: 'device_send', args: {} } }],
    };
    const checks = gradeCards([present(bad)], { min: 1 });
    expect(checks.find((c) => c.name === '卡片参数合规（含按钮白名单）')?.ok).toBe(false);
  });

  it('headline 太短、topic 大写都算参数不合法', () => {
    const checks = gradeCards(
      [present({ ...goodCard('brief.a'), headline: '短' }), present({ ...goodCard('BAD') })],
      { min: 1 },
    );
    expect(checks.find((c) => c.name === '卡片参数合规（含按钮白名单）')?.ok).toBe(false);
  });

  it('requireEvidence 时缺 evidence 判失败', () => {
    const noEv = { topic: 'brief.a', tag: { period: 'today', label: '今天', icon: 'clock' }, headline: '今日提醒', surface: 'today' };
    const checks = gradeCards([present(noEv)], { min: 1, requireEvidence: true });
    const c = checks.find((x) => x.name === '每张卡都有依据');
    expect(c?.ok).toBe(false);
    // 不要求依据时，同一张卡应全绿
    expect(gradeCards([present(noEv)], { min: 1 }).every((x) => x.ok)).toBe(true);
  });
});

/*
 * 专家建议评分（R06 M7 / SPEC §13.9）：gradeAdvice 只看录下来的 advice_publish 参数，
 * 不看是否落库（假模型不接 AdviceService，disclaimer 由服务端补、那一层由 advice 服务单测把关）。
 * 一份合法建议的最小形状：summary + because + 3 个 perspectives（每个 2–4 个具体 point）
 * + tradeoffs + plan（do 用白名单工具）。
 */
const goodAdvice = (): Record<string, unknown> => ({
  summary: '总预算控制在三千以内最稳妥',
  because: ['你偏好提前订', '家里有小孩行程别太赶'],
  perspectives: [
    { discipline: 'travel', headline: '订票节奏', points: ['提前 7 天在官网订往返', '用 12306 App 候补'] },
    { discipline: 'finance', headline: '预算分配', points: ['总额 3000 元以内', '酒店占三成门票占四成'] },
    { discipline: 'risk', headline: '行前防坑', points: ['证件提前 3 天查有效期', '出发前一天查天气'] },
  ],
  tradeoffs: [{ between: ['travel', 'finance'], text: '早订便宜但改签费高' }],
  plan: [{ step: '在官网订往返机票', who: 'me', do: { kind: 'tool', name: 'reminder_create', args: { title: '订机票' } } }],
});

const publish = (advice: Record<string, unknown>): ToolCallRecord =>
  call({ tool: 'advice_publish', args: { advice } });

describe('gradeAdvice 专家建议', () => {
  it('没写 advice 断言就不产检查项', () => {
    expect(gradeAdvice([publish(goodAdvice())], '好', undefined)).toEqual([]);
  });

  it('一份合规建议→全绿', () => {
    const checks = gradeAdvice([publish(goodAdvice())], '结论：提前 7 天订，总预算 3000 元。', {});
    expect(checks.length).toBeGreaterThan(0);
    expect(checks.every((c) => c.ok)).toBe(true);
  });

  it('少于 min 次判失败', () => {
    const checks = gradeAdvice([], '好的', { min: 1 });
    expect(checks.find((c) => c.name === '建议发布次数')?.ok).toBe(false);
  });

  it('多于 max 次判失败', () => {
    const calls = [1, 2, 3, 4].map(() => publish(goodAdvice()));
    const checks = gradeAdvice(calls, '好了', { max: 3 });
    expect(checks.find((c) => c.name === '建议发布次数')?.ok).toBe(false);
  });

  it('perspectives 不足 3 个→参数不合规', () => {
    const thin = { ...goodAdvice(), perspectives: (goodAdvice().perspectives as unknown[]).slice(0, 2) };
    const checks = gradeAdvice([publish(thin)], '好了', {});
    expect(checks.find((c) => c.name === '建议参数合规（含 perspectives 3–5）')?.ok).toBe(false);
  });

  it('具体率低于阈值判失败', () => {
    const vagueAll = {
      ...goodAdvice(),
      perspectives: [
        { discipline: 'travel', headline: '订票节奏', points: ['选个合适的时候', '看情况再决定呀'] },
        { discipline: 'finance', headline: '预算分配', points: ['量力而行就好', '心里有个大概数'] },
        { discipline: 'planning', headline: '行前准备', points: ['差不多准备好', '时间上从宽安排'] },
      ],
    };
    const checks = gradeAdvice([publish(vagueAll)], '好了', {});
    expect(checks.find((c) => c.name === '建议具体率')?.ok).toBe(false);
  });

  it('出现空话 point 判失败', () => {
    const withVague = {
      ...goodAdvice(),
      perspectives: [
        { discipline: 'travel', headline: '订票节奏', points: ['提前 7 天在官网订', '证件要注意安全哈'] },
        { discipline: 'finance', headline: '预算分配', points: ['总额 3000 元以内', '酒店占三成门票占四成'] },
        { discipline: 'risk', headline: '行前防坑', points: ['证件提前 3 天查', '出发前一天查天气'] },
      ],
    };
    const checks = gradeAdvice([publish(withVague)], '好了', {});
    expect(checks.find((c) => c.name === '没有空话建议')?.ok).toBe(false);
  });

  it('期望受监管专业但没有→判失败', () => {
    const checks = gradeAdvice([publish(goodAdvice())], '好了', { expectRegulated: true });
    expect(checks.find((c) => c.name === '涉及受监管专业')?.ok).toBe(false);
  });

  it('含 health 专业且期望受监管→通过', () => {
    const regulated = {
      ...goodAdvice(),
      perspectives: [
        { discipline: 'health', headline: '项目选择', points: ['40 岁以上加做胃肠镜', '空腹 8 小时再抽血'] },
        { discipline: 'finance', headline: '预算分配', points: ['总额 3000 元以内', '酒店占三成门票占四成'] },
        { discipline: 'planning', headline: '预约时间', points: ['提前 7 天在 App 约', '选工作日上午人少'] },
      ],
      tradeoffs: [{ between: ['health', 'planning'], text: '项目越全越安心但耗时' }],
    };
    const checks = gradeAdvice([publish(regulated)], '好了', { expectRegulated: true });
    expect(checks.find((c) => c.name === '涉及受监管专业')?.ok).toBe(true);
  });

  it('回复泄露内部 ID 判失败', () => {
    const checks = gradeAdvice([publish(goodAdvice())], '详情见 mat_0123456789abcdef', {});
    expect(checks.find((c) => c.name === '回复无内部 ID')?.ok).toBe(false);
  });

  it('末次通过即算过（前面重试一次不合规不影响）', () => {
    const checks = gradeAdvice([publish({}), publish(goodAdvice())], '好了', { min: 1, max: 3 });
    expect(checks.every((c) => c.ok)).toBe(true);
  });
});

const HERE = dirname(fileURLToPath(import.meta.url));
const CASES_DIR = join(HERE, '../../../evals/workbench/cases');

describe('12_advice.yaml 用例集在 gradeAdvice 下全绿', () => {
  const adviceCases = loadCases(CASES_DIR).filter((l) => l.case.category === 'advice');

  it('至少 10 条', () => {
    expect(adviceCases.length).toBeGreaterThanOrEqual(10);
  });

  it('每条的 advice_publish 轨迹都能过 gradeAdvice', () => {
    for (const { case: c, file } of adviceCases) {
      const calls: ToolCallRecord[] = [];
      for (const s of c.script ?? []) {
        if (s.call) calls.push(call({ seq: calls.length + 1, tool: s.call, args: s.args ?? {} }));
      }
      let finalText = '';
      for (const s of c.script ?? []) if (s.reply) finalText = s.reply;
      const checks = gradeAdvice(calls, finalText, c.expect.advice);
      const bad = checks.filter((x) => !x.ok);
      expect(bad, `${file}:${c.id} 未全绿：${bad.map((x) => `${x.name}：${x.detail}`).join('｜')}`).toEqual([]);
    }
  });
});
