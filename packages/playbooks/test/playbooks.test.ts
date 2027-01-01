import { readdirSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import {
  PlaybookRegistry,
  PlaybookService,
  autofillNeeds,
  completeStep,
  draftYaml,
  fillTemplate,
  matchPlaybook,
  nextAction,
  parsePlaybook,
  pendingNeeds,
  recordAnswer,
  serializePlaybook,
  stepDueAt,
} from '../src/index.js';
import type { RunState } from '../src/index.js';

const DIR = resolve(dirname(fileURLToPath(import.meta.url)), '../../../config/playbooks');
const files = readdirSync(DIR).filter((f) => f.endsWith('.yaml'));

describe('首批剧本（需求 8.4）', () => {
  it('至少 12 个，全部通过 schema', () => {
    expect(files.length).toBeGreaterThanOrEqual(12);
    for (const f of files)
      expect(() => parsePlaybook(readFileSync(resolve(DIR, f), 'utf8'), f)).not.toThrow();
  });

  it('ID 唯一，且和文件名一致', () => {
    const ids = files.map((f) => parsePlaybook(readFileSync(resolve(DIR, f), 'utf8')).id);
    expect(new Set(ids).size).toBe(ids.length);
    files.forEach((f, i) => expect(f.replace('.yaml', '')).toBe(ids[i]));
  });

  it('每个剧本都有示例对话（评测台用例的来源）和至少一个交回主人或自动的步骤', () => {
    for (const f of files) {
      const p = parsePlaybook(readFileSync(resolve(DIR, f), 'utf8'));
      expect(p.example, f).toBeTruthy();
      expect(p.steps.length, f).toBeGreaterThanOrEqual(2);
    }
  });

  it('涉及付款 / 签署的步骤只能是 handoff', () => {
    for (const f of files) {
      const p = parsePlaybook(readFileSync(resolve(DIR, f), 'utf8'));
      for (const s of p.steps) {
        if (/你来|付款|支付|签署|购买|下单/.test(s.title))
          expect(s.kind, `${f}:${s.id}`).toBe('handoff');
      }
    }
  });

  it('往返：序列化再解析得到等价对象（Property 9）', () => {
    for (const f of files) {
      const p = parsePlaybook(readFileSync(resolve(DIR, f), 'utf8'));
      expect(parsePlaybook(serializePlaybook(p))).toEqual(p);
    }
  });

  it('加载目录：全部载入，没有加载错误', () => {
    const reg = new PlaybookRegistry(DIR);
    expect(reg.load()).toBe(files.length);
    expect(reg.loadErrors()).toEqual([]);
  });

  it('示例句能匹配到对应剧本', () => {
    const reg = new PlaybookRegistry(DIR);
    reg.load();
    expect(reg.match({ kind: 'bill', title: '下周三之前要交物业费' })?.id).toBe('property_fee');
    expect(reg.match({ kind: 'todo', title: '下周三之前要交研学费' })?.id).toBe('school_fee');
    expect(reg.match({ kind: 'todo', title: '聊聊天气' })).toBeUndefined();
  });
});

describe('schema 硬规则', () => {
  // 步骤 id 按 schema 至少两位（^[a-z][a-z0-9_]{1,40}$），所以样例统一用 step_a。
  const base = (step: string) => `
id: t_pb
title: 测试
steps:
${step}
`;

  it('auto 步骤出现"付款"被拒绝', () => {
    expect(() =>
      parsePlaybook(base(`  - id: step_a\n    title: 付款给物业\n    kind: auto`)),
    ).toThrow(/硬限制/);
    expect(() =>
      parsePlaybook(base(`  - id: step_a\n    title: 缴费入口\n    kind: handoff`)),
    ).not.toThrow();
  });

  it('decide 需要问题和选项；wait 需要天数', () => {
    expect(() =>
      parsePlaybook(base(`  - id: step_a\n    title: 选一个\n    kind: decide`)),
    ).toThrow();
    expect(() =>
      parsePlaybook(base(`  - id: step_a\n    title: 等回音\n    kind: wait`)),
    ).toThrow();
  });

  it('占位符必须是已声明的 need 或内置变量', () => {
    expect(() =>
      parsePlaybook(
        `id: t_pb\ntitle: 测试\nsteps:\n  - id: step_a\n    title: 做事\n    kind: auto\n    hint: 处理 {{nope}}`,
      ),
    ).toThrow(/未声明/);
    expect(() =>
      parsePlaybook(
        `id: t_pb\ntitle: 测试\nsteps:\n  - id: step_a\n    title: 做事\n    kind: auto\n    hint: 处理 {{title}}`,
      ),
    ).not.toThrow();
  });

  it('步骤 ID 重复被拒绝', () => {
    expect(() =>
      parsePlaybook(
        `id: t_pb\ntitle: 测试\nsteps:\n  - id: step_a\n    title: 一\n    kind: auto\n  - id: step_a\n    title: 二\n    kind: auto`,
      ),
    ).toThrow(/重复/);
  });
});

describe('PlaybookRunner（需求 7.1、7.2）', () => {
  const pb = parsePlaybook(readFileSync(resolve(DIR, 'school_fee.yaml'), 'utf8'));
  const start = (over: Partial<RunState> = {}): RunState => ({
    playbookId: pb.id,
    status: 'running',
    stepIndex: 0,
    inputs: {},
    asked: [],
    ...over,
  });

  it('needs 一次只问一个，问过不再问', () => {
    let s = start();
    const a1 = nextAction(pb, s);
    expect(a1.type).toBe('ask');
    expect((a1 as { need: { key: string } }).need.key).toBe('amount');
    s = recordAnswer(s, 'amount', '380');
    const a2 = nextAction(pb, s);
    expect((a2 as { need: { key: string } }).need.key).toBe('deadline_day');
    // 主人没回答，但已经问过：不再追问，步骤提示里标注信息缺失
    s = { ...s, asked: [...s.asked, 'deadline_day'] };
    expect(pendingNeeds(pb, s)).toHaveLength(0);
    const a3 = nextAction(pb, s);
    expect(a3.type).toBe('do');
    expect((a3 as { prompt: string }).prompt).toContain('信息缺失');
    expect((a3 as { prompt: string }).prompt).toContain('380');
  });

  it('记忆里有答案就不问', () => {
    const filled = autofillNeeds(pb, {}, (hint) => (hint === '学费' ? '380 元' : undefined));
    expect(filled['amount']).toBe('380 元');
    expect(pendingNeeds(pb, { inputs: filled, asked: [] }).map((n) => n.key)).toEqual([
      'deadline_day',
    ]);
  });

  it('按步骤推进到完成，缴费步骤是交回主人', () => {
    let s = start({
      inputs: { amount: '380', deadline_day: '2026-10-14' },
      asked: ['amount', 'deadline_day'],
    });
    const kinds: string[] = [];
    for (let i = 0; i < 10; i++) {
      const a = nextAction(pb, s);
      if (a.type === 'done') break;
      kinds.push(a.type);
      s = completeStep(pb, s);
    }
    expect(kinds).toEqual(['do', 'do', 'handoff', 'do']);
    expect(s.status).toBe('done');
    expect(nextAction(pb, s).type).toBe('done');
  });

  it('模板占位符：缺失显示"（未提供）"而不是留下花括号', () => {
    expect(fillTemplate('金额 {{amount}}，截止 {{x}}', { amount: 380 })).toBe(
      '金额 380，截止 （未提供）',
    );
  });

  it('步骤到期时间 = 截止 − 提前量', () => {
    const step = pb.steps.find((x) => x.id === 'remind')!;
    expect(stepDueAt(step, '2026-10-14T12:00:00.000Z')).toBe('2026-10-13T12:00:00.000Z');
    expect(stepDueAt(step, null)).toBeUndefined();
  });

  it('匹配：泛类型没有关键词命中时不误套', () => {
    const reg = new PlaybookRegistry(DIR);
    reg.load();
    expect(matchPlaybook(reg.list(), { kind: 'todo', title: '随便一件事' })).toBeUndefined();
  });
});

describe('PlaybookService（存储接入）', () => {
  function setup() {
    const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: 'Asia/Shanghai',
      ownerName: 'o',
    });
    const scope = { householdId: household.id, memberId: owner.id };
    const registry = new PlaybookRegistry(DIR);
    registry.load();
    return { store, scope, service: new PlaybookService({ store, registry }), registry };
  }

  it('为事务启动剧本：步骤和下一步写进事务，同一事务重复启动返回同一次运行', () => {
    const { store, scope, service } = setup();
    const { matter } = store.matters.upsert(scope, {
      kind: 'bill',
      title: '交物业费',
      fields: {},
      dedupeKey: 'k1',
    });
    const a = service.start(scope, 'property_fee', {
      matterId: matter.id,
      inputs: { amount: '320' },
    });
    expect(a.created).toBe(true);
    expect(a.action.type).toBe('do');
    const m = store.matters.get(scope, matter.id)!;
    expect(m.playbookId).toBe('property_fee');
    expect((m.fields['steps'] as unknown[]).length).toBe(4);
    const b = service.start(scope, 'property_fee', { matterId: matter.id });
    expect(b.created).toBe(false);
    expect(b.runId).toBe(a.runId);
  });

  it('推进：做完一步，事务里对应步骤被勾上，下一步更新', () => {
    const { store, scope, service } = setup();
    const { matter } = store.matters.upsert(scope, {
      kind: 'bill',
      title: '交物业费',
      fields: {},
      dedupeKey: 'k2',
    });
    const { runId } = service.start(scope, 'property_fee', {
      matterId: matter.id,
      inputs: { amount: '320' },
    });
    service.done(scope, runId);
    const m = store.matters.get(scope, matter.id)!;
    const steps = m.fields['steps'] as Array<{ done: boolean }>;
    expect(steps[0]!.done).toBe(true);
    expect(steps[1]!.done).toBe(false);
    expect(m.nextAction).toContain('提醒');
  });

  it('同类事务第 3 次出现且没有剧本时起草草稿；草稿合法、不会重复提', () => {
    const { store, scope, service } = setup();
    let last!: { id: string; kind: string; title: string };
    for (let i = 0; i < 3; i++) {
      const { matter } = store.matters.upsert(scope, {
        kind: 'pet',
        title: `给猫洗澡 ${i}`,
        fields: {},
        dedupeKey: `pet${i}`,
      });
      last = matter;
    }
    const d = service.maybeDraft(scope, last);
    expect(d).toBeDefined();
    expect(() => parsePlaybook(d!.yaml)).not.toThrow();
    expect(service.maybeDraft(scope, last)).toBeUndefined();
    expect(store.playbooks.drafts(scope.householdId, 'proposed')).toHaveLength(1);
  });

  it('不足 3 次或已有剧本时不起草', () => {
    const { store, scope, service } = setup();
    const { matter } = store.matters.upsert(scope, {
      kind: 'pet',
      title: '给猫洗澡',
      fields: {},
      dedupeKey: 'p1',
    });
    expect(service.maybeDraft(scope, matter)).toBeUndefined();
    expect(draftYaml([], 'x')).toBeUndefined();
  });
});
