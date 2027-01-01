import { describe, expect, it } from 'vitest';
import { PolicyEngine } from '../src/index.js';
import type { ActionContext } from '../src/index.js';

const base: ActionContext = {
  memberId: 'mbr_1',
  origin: 'user',
  domain: 'reminder',
  action: 'reminder_create',
  risk: 'write',
  external: false,
  reversible: true,
};

const engine = (paused = false, grant?: string) =>
  new PolicyEngine(() => ({ paused }), grant ? { match: () => ({ grantId: grant }) } : undefined);

describe('PolicyEngine', () => {
  it('只读直接允许（即使暂停）', () => {
    expect(engine(true).decide({ ...base, risk: 'read' }).kind).toBe('allow');
  });

  it('可撤销的本地写入直接允许', () => {
    expect(engine().decide(base)).toMatchObject({
      kind: 'allow',
      rule: 'default.reversible_write',
    });
  });

  it('删除 / 不可逆需要确认', () => {
    expect(engine().decide({ ...base, risk: 'destructive', reversible: false }).kind).toBe(
      'confirm',
    );
    expect(engine().decide({ ...base, reversible: false }).kind).toBe('confirm');
  });

  it('对外操作需要确认', () => {
    expect(engine().decide({ ...base, external: true }).kind).toBe('confirm');
  });

  it('暂停时所有写操作需要确认', () => {
    expect(engine(true).decide(base)).toMatchObject({ kind: 'confirm', rule: 'hard.paused' });
  });

  it('外部内容触发的对外或破坏性操作需要确认，且授权规则不能覆盖', () => {
    const e = engine(false, 'grt_1');
    expect(e.decide({ ...base, origin: 'untrusted_content', external: true }).kind).toBe('confirm');
    expect(e.decide({ ...base, origin: 'untrusted_content', risk: 'destructive' }).kind).toBe(
      'confirm',
    );
  });

  it('涉及资金一律交给人，授权规则也不能覆盖', () => {
    const e = engine(false, 'grt_1');
    expect(e.decide({ ...base, domain: 'payment' }).kind).toBe('handoff');
    expect(e.decide({ ...base, amount: { value: 100, currency: 'CNY' } }).kind).toBe('handoff');
  });

  it('命中授权规则时允许对外操作', () => {
    expect(engine(false, 'grt_1').decide({ ...base, external: true })).toMatchObject({
      kind: 'allow',
      grantId: 'grt_1',
    });
  });
});
