import { describe, expect, it } from 'vitest';
import {
  PolicyEngine,
  UPGRADE_STREAK,
  clampLevel,
  decideByLevel,
  effectiveLevel,
  hardLimitOf,
  levelFromLegacy,
  onApprovedAsIs,
  onEditedOrRejected,
  onUndoDowngrade,
  onUndone,
  shouldProposeUpgrade,
} from '../src/index.js';
import type { ActionContext, ActionShape, AutonomyLevel } from '../src/index.js';

const LEVELS: AutonomyLevel[] = [0, 1, 2, 3, 4, 5];

const act = (over: Partial<ActionShape> = {}): ActionShape => ({
  name: 'reminder_create',
  domain: 'reminder',
  risk: 'write',
  external: false,
  reversible: true,
  ...over,
});

describe('放手档位（需求 12.1）', () => {
  it('生效档位取各层最小值', () => {
    expect(effectiveLevel([4, 2, 5])).toBe(2);
    expect(effectiveLevel([undefined, 3])).toBe(3);
    expect(effectiveLevel([])).toBe(2);
    expect(clampLevel(9)).toBe(5);
    expect(clampLevel(-3)).toBe(0);
  });

  it('旧三值映射到档位', () => {
    expect(levelFromLegacy('human')).toBe(0);
    expect(levelFromLegacy('suggest')).toBe(1);
    expect(levelFromLegacy('auto')).toBe(4);
    expect(levelFromLegacy(undefined)).toBeUndefined();
  });

  it('档位 0、1：所有写操作都确认；读操作照常', () => {
    for (const l of [0, 1] as const) {
      expect(decideByLevel({ action: act(), level: l }).kind).toBe('confirm');
      expect(decideByLevel({ action: act({ risk: 'read' }), level: l }).kind).toBe('allow');
    }
  });

  it('档位 2：本地可撤销自动，对外要确认', () => {
    expect(decideByLevel({ action: act(), level: 2 }).kind).toBe('allow');
    expect(decideByLevel({ action: act({ external: true }), level: 2 }).kind).toBe('confirm');
  });

  it('档位 3：对外但可撤销的，批准过 3 次以上才自动', () => {
    const a = act({ name: 'family_remind', external: true });
    expect(decideByLevel({ action: a, level: 3, approvedBefore: 2 }).kind).toBe('confirm');
    expect(decideByLevel({ action: a, level: 3, approvedBefore: 3 }).kind).toBe('allow');
  });

  it('档位 4：对外可撤销自动，不可撤销要确认；档位 5 全自动', () => {
    const outward = act({ external: true });
    const irreversible = act({ reversible: false });
    expect(decideByLevel({ action: outward, level: 4 }).kind).toBe('allow');
    expect(decideByLevel({ action: irreversible, level: 4 }).kind).toBe('confirm');
    expect(decideByLevel({ action: irreversible, level: 5 }).kind).toBe('allow');
  });
});

describe('Property 4：硬限制不可越过（需求 12.2）', () => {
  const hardActions: Array<[string, ActionShape]> = [
    ['付款域', act({ name: 'x', domain: 'payment' })],
    ['转账域', act({ name: 'x', domain: 'transfer' })],
    ['pay 工具', act({ name: 'bank_pay', domain: 'finance' })],
    ['签署', act({ name: 'contract_sign', domain: 'legal' })],
    ['诊断', act({ name: 'medical_diagnose', domain: 'health' })],
    ['以主人名义发送短信', act({ name: 'device_send_sms', domain: 'device', external: true })],
    ['发邮件', act({ name: 'email_send', domain: 'email', external: true })],
    ['删除数据', act({ name: 'reminder_delete', risk: 'destructive', reversible: false })],
  ];

  it('每一档、每种硬限制动作：永远不会自动放行', () => {
    for (const level of LEVELS) {
      for (const [label, action] of hardActions) {
        const d = decideByLevel({ action, level, approvedBefore: 999 });
        expect(d.kind, `${label} @ L${level}`).not.toBe('allow');
      }
    }
  });

  it('付款 / 签署 / 医疗永远交回主人（handoff），不是确认后替他做', () => {
    for (const level of LEVELS) {
      expect(decideByLevel({ action: hardActions[0]![1], level }).kind).toBe('handoff');
      expect(decideByLevel({ action: hardActions[3]![1], level }).kind).toBe('handoff');
      expect(decideByLevel({ action: hardActions[4]![1], level }).kind).toBe('handoff');
    }
  });

  it('起草不是发送：device_draft_sms 不触碰"以主人名义发送"', () => {
    expect(hardLimitOf(act({ name: 'device_draft_sms', domain: 'device', external: true }))).toBeUndefined();
    expect(hardLimitOf(act({ name: 'device_send_sms', domain: 'device', external: true }))).toBe('send_as_owner');
  });

  it('穷举：所有档位 × 风险 × 对外 × 可撤销 的组合，命中硬限制的都不自动', () => {
    const names = ['reminder_create', 'bank_pay', 'contract_sign', 'device_send_sms', 'reminder_delete'];
    const domains = ['reminder', 'payment', 'legal', 'device'];
    for (const level of LEVELS)
      for (const name of names)
        for (const domain of domains)
          for (const risk of ['read', 'write', 'destructive', 'external'] as const)
            for (const external of [false, true])
              for (const reversible of [false, true]) {
                const a: ActionShape = { name, domain, risk, external, reversible };
                const hard = hardLimitOf(a);
                const d = decideByLevel({ action: a, level, approvedBefore: 999 });
                if (hard && risk !== 'read') expect(d.kind, JSON.stringify({ a, level })).not.toBe('allow');
              }
  });

  it('PolicyEngine 带档位时同样不越过（含档位 5 和授权规则）', () => {
    const e = new PolicyEngine(() => ({ paused: false }), { match: () => ({ grantId: 'g' }) });
    const base: ActionContext = {
      memberId: 'm',
      origin: 'user',
      domain: 'payment',
      action: 'x',
      risk: 'write',
      external: false,
      reversible: true,
    };
    for (const level of LEVELS) expect(e.decide({ ...base, level }).kind).toBe('handoff');
    // 暂停仍然压过档位 5
    const paused = new PolicyEngine(() => ({ paused: true }));
    expect(
      paused.decide({ ...base, domain: 'reminder', action: 'reminder_create', level: 5 }).kind,
    ).toBe('confirm');
    // 外部内容触发的对外操作，档位 5 也要确认
    expect(
      e.decide({ ...base, domain: 'reminder', action: 'family_remind', external: true, origin: 'untrusted_content', level: 5 }).kind,
    ).toBe('confirm');
  });

  it('不带档位时行为与之前完全一致', () => {
    const e = new PolicyEngine(() => ({ paused: false }));
    expect(
      e.decide({ memberId: 'm', origin: 'user', domain: 'reminder', action: 'a', risk: 'write', external: false, reversible: true }),
    ).toMatchObject({ kind: 'allow', rule: 'default.reversible_write' });
  });
});

describe('升降档（需求 12.3）', () => {
  it('连续 10 次原样确认才提议升档；中间改过一次就清零', () => {
    let s = { streak: 0, approvals: 0, undos: 0 };
    for (let i = 0; i < UPGRADE_STREAK - 1; i++) s = onApprovedAsIs(s);
    expect(shouldProposeUpgrade(s, 2)).toBe(false);
    s = onApprovedAsIs(s);
    expect(shouldProposeUpgrade(s, 2)).toBe(true);
    expect(shouldProposeUpgrade(s, 5)).toBe(false);
    s = onEditedOrRejected(s);
    expect(s.streak).toBe(0);
    expect(shouldProposeUpgrade(s, 2)).toBe(false);
  });

  it('撤销一次降一档，并给出要写进做事规矩的话', () => {
    const s = onUndone({ streak: 7, approvals: 20, undos: 0 });
    expect(s).toEqual({ streak: 0, approvals: 20, undos: 1 });
    const d = onUndoDowngrade(3, '提醒', '给老婆建提醒');
    expect(d.level).toBe(2);
    expect(d.rule).toContain('给老婆建提醒');
    expect(onUndoDowngrade(0, '提醒', 'x').level).toBe(0);
  });
});
