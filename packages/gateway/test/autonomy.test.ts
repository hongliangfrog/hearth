/**
 * 放手档位服务（需求 12.1–12.3）：类别归属、生效档位、连续原样确认升档提议、撤销降档。
 * 用内存库跑真实的 autonomy_level / autonomy_stat 读写；7 天门槛用真实时钟（测试内不会跨天）。
 */
import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { AutonomyService, categoryOf } from '../src/autonomy.js';
import type { AutonomyCategory } from '../src/autonomy.js';

const SECRET = 'test-secret-test-secret-test-secret-00';

function setup(
  config: { defaultLevel: number; levels: Record<string, number> } = { defaultLevel: 2, levels: {} },
  charter?: (tool: string, args: Record<string, unknown>) => 'auto' | 'suggest' | 'human' | undefined,
) {
  const store: Store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const proposed: Array<{ category: string; from: number; title: string; body: string }> = [];
  const rules: string[] = [];
  const svc = new AutonomyService({
    store,
    config,
    charter,
    propose: (s, p) => {
      expect(s).toBe(scope);
      proposed.push({ category: p.category, from: p.from, title: p.title, body: p.body });
    },
    writeRule: (s, rule) => {
      expect(s).toBe(scope);
      rules.push(rule);
    },
  });
  const approves = (n: number, tool = { name: 'reminder_create', domain: 'reminder' }) => {
    for (let i = 0; i < n; i++) svc.record(scope, tool, 'approved_as_is');
  };
  return { store, scope, svc, proposed, rules, approves };
}

describe('categoryOf：工具归到事情类别', () => {
  const cases: Array<{ name: string; domain: string; want: AutonomyCategory }> = [
    { name: 'reminder_create', domain: 'reminder', want: 'reminder' },
    { name: 'reminder_list', domain: 'butler', want: 'reminder' },
    { name: 'todo_add', domain: 'reminder', want: 'reminder' },
    { name: 'finance_record', domain: 'butler', want: 'finance' },
    { name: 'budget_set', domain: 'butler', want: 'finance' },
    { name: 'txn_tag', domain: 'finance', want: 'finance' },
    { name: 'matter_create', domain: 'butler', want: 'matter' },
    { name: 'matter_decide', domain: 'butler', want: 'matter' },
    { name: 'plan_build', domain: 'butler', want: 'matter' },
    { name: 'playbook_start', domain: 'butler', want: 'matter' },
    { name: 'memory_save', domain: 'memory', want: 'memory' },
    { name: 'memory_search', domain: 'butler', want: 'memory' },
    { name: 'family_remind', domain: 'butler', want: 'family' },
    { name: 'device_alarm_set', domain: 'device', want: 'device' },
    { name: 'web_fetch', domain: 'web', want: 'other' },
    { name: 'capability_request', domain: 'butler', want: 'other' },
  ];
  for (const c of cases) {
    it(`${c.name}（${c.domain}）→ ${c.want}`, () => {
      expect(categoryOf({ name: c.name, domain: c.domain })).toBe(c.want);
    });
  }

  it('家人提醒优先于设备前缀：family_remind 不是 device', () => {
    expect(categoryOf({ name: 'family_remind', domain: 'device' })).toBe('family');
  });
});

describe('生效档位 = min(类别档, 宪章上限)（需求 12.1）', () => {
  it('没设过就用配置里的默认档', () => {
    const { svc, scope } = setup({ defaultLevel: 2, levels: {} });
    const p = svc.provider();
    const r = p.resolve(scope, { name: 'reminder_create', domain: 'reminder' }, {});
    expect(r?.level).toBe(2);
  });

  it('宪章只能收紧：auto（→4）不会把 2 档放宽', () => {
    const { svc, scope } = setup({ defaultLevel: 2, levels: {} }, () => 'auto');
    expect(svc.provider().resolve(scope, { name: 'reminder_create', domain: 'reminder' }, {})?.level).toBe(2);
  });

  it('宪章 suggest（→1）、human（→0）会把档位压下去', () => {
    for (const [legacy, want] of [['suggest', 1], ['human', 0]] as const) {
      const { svc, scope } = setup({ defaultLevel: 4, levels: {} }, () => legacy);
      const r = svc.provider().resolve(scope, { name: 'memory_save', domain: 'memory' }, {});
      expect(r?.level).toBe(want);
    }
  });

  it('类别档低于默认档时按类别档；设置页读到的也是这个值', () => {
    const { svc, scope } = setup({ defaultLevel: 2, levels: { reminder: 0 } });
    expect(svc.provider().resolve(scope, { name: 'reminder_create', domain: 'reminder' }, {})?.level).toBe(0);
    const s = svc.snapshot(scope);
    expect(s.defaultLevel).toBe(2);
    expect(s.categories.find((c) => c.category === 'reminder')?.level).toBe(0);
  });

  it('主人在设置里手动设档后立刻生效，并写一条审计', () => {
    const { svc, scope, store } = setup();
    expect(svc.setLevel(scope, 'finance', 4)).toBe(4);
    expect(svc.provider().resolve(scope, { name: 'finance_record', domain: 'finance' }, {})?.level).toBe(4);
    const last = store.audit.list(scope.householdId, { action: 'autonomy.set', limit: 1 })[0];
    expect(last?.action).toBe('autonomy.set');
    expect(last?.detail).toMatchObject({ category: 'finance', level: 4 });
  });

  it('档位越界会被夹到 0–5', () => {
    const { svc, scope } = setup();
    expect(svc.setLevel(scope, 'matter', 9)).toBe(5);
    expect(svc.setLevel(scope, 'matter', -3)).toBe(0);
    expect(svc.setLevel(scope, 'default', 2.7)).toBe(2);
  });

  it('第 3 档要看该类别被原样批准的次数', () => {
    const { svc, scope, approves } = setup({ defaultLevel: 3, levels: {} });
    const p = svc.provider();
    expect(p.resolve(scope, { name: 'reminder_create', domain: 'reminder' }, {})?.approvedBefore).toBe(0);
    approves(4);
    expect(p.resolve(scope, { name: 'reminder_create', domain: 'reminder' }, {})?.approvedBefore).toBe(4);
  });
});

describe('连续原样确认 → 提议升档（需求 12.3）', () => {
  it('第 10 次才提议，同一类别 7 天内不再重复提议', () => {
    const { svc, scope, proposed, approves } = setup();
    approves(9);
    expect(proposed).toHaveLength(0);
    approves(1);
    expect(proposed).toHaveLength(1);
    expect(proposed[0]!.category).toBe('reminder');
    expect(proposed[0]!.from).toBe(2);
    expect(proposed[0]!.title).toContain('提醒');
    expect(proposed[0]!.body).toContain('10');
    expect(svc.snapshot(scope).categories.find((c) => c.category === 'reminder')?.streak).toBe(10);
    // 再攒够 10 次也不会第二次打扰主人
    approves(12);
    expect(proposed).toHaveLength(1);
  });

  it('中间改过一次就清零，不到 10 次不会提议', () => {
    const { scope, svc, proposed, approves } = setup();
    approves(9);
    svc.record(scope, { name: 'reminder_create', domain: 'reminder' }, 'edited_or_rejected');
    approves(9);
    expect(proposed).toHaveLength(0);
    expect(svc.snapshot(scope).categories.find((c) => c.category === 'reminder')?.streak).toBe(9);
    svc.record(scope, { name: 'reminder_create', domain: 'reminder' }, 'approved_as_is');
    expect(proposed).toHaveLength(1);
  });

  it('各类别独立计数', () => {
    const { scope, svc, proposed } = setup();
    for (let i = 0; i < 10; i++) svc.record(scope, { name: 'memory_save', domain: 'memory' }, 'approved_as_is');
    expect(proposed).toHaveLength(1);
    expect(proposed[0]!.category).toBe('memory');
    svc.record(scope, { name: 'reminder_create', domain: 'reminder' }, 'approved_as_is');
    expect(proposed).toHaveLength(1);
  });

  it('已经是最满档（5）不再提议', () => {
    const { scope, svc, proposed } = setup();
    svc.setLevel(scope, 'reminder', 5);
    for (let i = 0; i < 30; i++) svc.record(scope, { name: 'reminder_create', domain: 'reminder' }, 'approved_as_is');
    expect(proposed).toHaveLength(0);
  });
});

describe('点头升档与撤销降档（需求 12.3、12.4）', () => {
  it('acceptUpgrade 升一档，并把连续次数与提议时间清零', () => {
    const { scope, svc, store } = setup();
    for (let i = 0; i < 10; i++) svc.record(scope, { name: 'reminder_create', domain: 'reminder' }, 'approved_as_is');
    expect(svc.acceptUpgrade(scope, 'reminder')).toBe(3);
    const st = store.autonomy.stat(scope, 'reminder');
    expect(st.streak).toBe(0);
    expect(st.proposedAt).toBeNull();
    expect(st.approvals).toBe(10);
    // 攒够新的 10 次才会再提一次
    for (let i = 0; i < 10; i++) svc.record(scope, { name: 'reminder_create', domain: 'reminder' }, 'approved_as_is');
    expect(store.autonomy.stat(scope, 'reminder').proposedAt).not.toBeNull();
  });

  it('撤销一次：降一档、写一条做事规矩、撤销数 +1', () => {
    const { scope, svc, rules, store } = setup();
    svc.setLevel(scope, 'reminder', 3);
    for (let i = 0; i < 5; i++) svc.record(scope, { name: 'reminder_create', domain: 'reminder' }, 'approved_as_is');
    const out = svc.onUndo(scope, { name: 'reminder_create', domain: 'reminder' }, '交物业费提醒');
    expect(out.level).toBe(2);
    expect(rules).toHaveLength(1);
    expect(rules[0]).toContain('交物业费提醒');
    expect(rules[0]).toContain('先问再做');
    const st = store.autonomy.stat(scope, 'reminder');
    expect(st.undos).toBe(1);
    expect(st.streak).toBe(0);
    expect(svc.provider().resolve(scope, { name: 'reminder_create', domain: 'reminder' }, {})?.level).toBe(2);
  });

  it('0 档再撤销也不会变成负数，仍然写规矩', () => {
    const { scope, svc, rules } = setup({ defaultLevel: 0, levels: {} });
    expect(svc.onUndo(scope, { name: 'memory_save', domain: 'memory' }, '记了一笔').level).toBe(0);
    expect(rules).toHaveLength(1);
  });

  it('撤销不影响别的类别档位', () => {
    const { scope, svc } = setup();
    svc.setLevel(scope, 'finance', 4);
    svc.onUndo(scope, { name: 'reminder_create', domain: 'reminder' }, 'x');
    expect(svc.provider().resolve(scope, { name: 'finance_record', domain: 'finance' }, {})?.level).toBe(4);
  });
});
