import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { createLogger } from '@hearth/core';
import {
  MatterEscalator,
  SignalIngestor,
  deadlineLocal,
  doneSteps,
  extractDeadline,
  nextEscalation,
} from '../src/index.js';
import type { LedgerView } from '../src/index.js';

const TODAY = '2026-10-07';
const TZ = 'Asia/Shanghai';

describe('截止信号抽取（需求 8.2）', () => {
  it('物业费 + 明确日期', () => {
    const h = extractDeadline('物业通知：请于10月15日前缴纳本季度物业费 ¥320', TODAY)!;
    expect(h).toMatchObject({ kind: 'fee', what: '物业费', date: '2026-10-15', amount: 320 });
    expect(deadlineLocal(h)).toBe('2026-10-15 20:00');
  });

  it('完整日期、月底、下周X、N 天内', () => {
    expect(extractDeadline('车险2026-11-02到期，请续保', TODAY)).toMatchObject({
      kind: 'insurance',
      date: '2026-11-02',
    });
    expect(extractDeadline('本月底前交房租', TODAY)).toMatchObject({
      kind: 'rent',
      date: '2026-10-31',
    });
    expect(extractDeadline('下周三前缴纳学费', TODAY)).toMatchObject({
      kind: 'fee',
      date: '2026-10-14',
    });
    expect(extractDeadline('身份证有效期将到期，5天内办理', TODAY)).toMatchObject({
      kind: 'document',
      date: '2026-10-12',
    });
  });

  it('已办完或没有截止语气的不产生截止', () => {
    expect(extractDeadline('物业费已缴，10月15日到账', TODAY)).toBeUndefined();
    expect(extractDeadline('上个月10月1日交过物业费', TODAY)).toBeUndefined();
    expect(extractDeadline('今天天气不错', TODAY)).toBeUndefined();
    expect(extractDeadline('请缴纳物业费', TODAY)).toBeUndefined();
  });

  it('月日已过去很久视为明年', () => {
    expect(extractDeadline('年检需在1月5日前完成', '2026-10-07')).toMatchObject({
      date: '2027-01-05',
    });
  });

  it('非法日期被忽略', () => {
    expect(extractDeadline('物业费2月30日前缴纳', TODAY)).toBeUndefined();
  });
});

describe('一句话交代 → 带截止的事务', () => {
  it('capture 识别出截止并写入 deadline_at（进入截止兜底）', () => {
    const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: TZ,
      ownerName: 'o',
    });
    const scope: Scope = { householdId: household.id, memberId: owner.id };
    const ing = new SignalIngestor({
      store,
      logger: createLogger({ level: 'silent' }),
      timezone: TZ,
      now: () => new Date('2026-10-07T02:00:00Z'),
    });
    const r = ing.capture(scope, 'tok', {
      text: '物业通知：请于10月15日前缴纳物业费320元',
      source: 'share',
    });
    const m = store.matters.get(scope, r.matter!.id)!;
    // 回话里的 kind 就是库里那一行的 kind：物业费抽得出截止 → 存成 bill，不是“todo”
    expect(r.kind).toBe(m.kind);
    expect(m.kind).toBe('bill');
    expect(m.deadlineAt).toBe('2026-10-15T12:00:00.000Z');
    expect(store.matters.withDeadlineBefore('2026-10-20T00:00:00.000Z').map((x) => x.id)).toContain(
      m.id,
    );
  });
});

const view = (over: Partial<LedgerView> = {}): LedgerView => ({
  id: 'mat_1',
  status: 'open',
  phase: 'active',
  assignee: 'steward',
  nextAt: null,
  deadlineAt: null,
  waitingOn: null,
  done: new Set(),
  ...over,
});
const NOW = new Date('2026-10-07T00:00:00Z');
const iso = (d: number) => new Date(NOW.getTime() + d * 86_400_000).toISOString();

describe('事务升级阶梯（需求 7.3、14.2）：等外部 → 催办 → 等你决定', () => {
  it('没到点不升级；暂停和已结案的不管', () => {
    expect(nextEscalation(view({ phase: 'waiting', nextAt: iso(1) }), NOW)).toBeUndefined();
    expect(nextEscalation(view({ phase: 'paused', nextAt: iso(-1) }), NOW)).toBeUndefined();
    expect(
      nextEscalation(view({ status: 'done', phase: 'waiting', nextAt: iso(-1) }), NOW),
    ).toBeUndefined();
  });

  it('等外部超时 → 第一次催办', () => {
    const e = nextEscalation(
      view({ phase: 'waiting', nextAt: iso(-0.5), waitingOn: '物业' }),
      NOW,
    )!;
    expect(e.step).toBe('nudge_external');
    expect(e.reason).toContain('物业');
  });

  it('催过了但没满 2 天：等着；满 2 天仍无回音 → 问主人', () => {
    const done = new Set(['nudge_external'] as const);
    expect(nextEscalation(view({ phase: 'waiting', nextAt: iso(-1), done }), NOW)).toBeUndefined();
    expect(nextEscalation(view({ phase: 'waiting', nextAt: iso(-2.5), done }), NOW)!.step).toBe(
      'ask_owner',
    );
  });

  it('每一级只触发一次', () => {
    const all = new Set(['nudge_external', 'ask_owner'] as const);
    expect(
      nextEscalation(view({ phase: 'waiting', nextAt: iso(-9), done: all }), NOW),
    ).toBeUndefined();
  });

  it('截止 3 天内且没人在办 → 升级给主人；管家在办 / 已在等你决定则不吵', () => {
    expect(nextEscalation(view({ assignee: null, deadlineAt: iso(2) }), NOW)!.step).toBe(
      'deadline_unowned',
    );
    expect(nextEscalation(view({ assignee: 'steward', deadlineAt: iso(2) }), NOW)).toBeUndefined();
    expect(
      nextEscalation(view({ assignee: null, phase: 'decide', deadlineAt: iso(2) }), NOW),
    ).toBeUndefined();
    expect(nextEscalation(view({ assignee: null, deadlineAt: iso(5) }), NOW)).toBeUndefined();
  });

  it('普通下一步到点只记录，不打扰', () => {
    expect(nextEscalation(view({ nextAt: iso(-0.1) }), NOW)!.step).toBe('due_next');
  });

  it('doneSteps 只认 nextAt 之后的升级记录（改期后重新计）', () => {
    const events = [
      { kind: 'escalation.nudge', createdAt: '2026-10-01T00:00:00.000Z' },
      { kind: 'escalation.ask_owner', createdAt: '2026-10-06T00:00:00.000Z' },
    ];
    expect([...doneSteps(events, '2026-10-05T00:00:00.000Z')]).toEqual(['ask_owner']);
    expect(doneSteps(events, null).size).toBe(2);
  });
});

describe('MatterEscalator 接入存储', () => {
  function setup() {
    const store: Store = createStore(
      openDatabase(':memory:'),
      'test-secret-test-secret-test-secret-00',
    );
    const { household, owner } = store.households.ensure({
      name: 'h',
      timezone: TZ,
      ownerName: 'o',
    });
    const scope: Scope = { householdId: household.id, memberId: owner.id };
    return { store, scope };
  }

  it('等外部超时：催办推送一次；再过 2 天：升级为等你决定', () => {
    const { store, scope } = setup();
    const { matter } = store.matters.upsert(scope, {
      kind: 'todo',
      title: '办居住证',
      fields: {},
      dedupeKey: 'k',
    });
    store.matters.patchLedger(scope, matter.id, {
      assignee: 'steward',
      phase: 'waiting',
      waitingOn: '街道办',
      nextAt: iso(-0.5),
    });

    let now = NOW;
    const esc = new MatterEscalator({ store, timezone: TZ, now: () => now });
    expect(esc.tick().map((e) => e.step)).toEqual(['nudge_external']);
    expect(esc.tick()).toEqual([]);

    now = new Date(NOW.getTime() + 2.6 * 86_400_000);
    expect(esc.tick().map((e) => e.step)).toEqual(['ask_owner']);
    const after = store.matters.get(scope, matter.id)!;
    expect(after.phase).toBe('decide');
    expect(esc.tick()).toEqual([]);
  });
});
