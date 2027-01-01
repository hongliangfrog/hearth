import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger, parseUserTime } from '@hearth/core';
import type { RawSignal } from '@hearth/signals';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { SignalIngestor, undoJournalEntry } from '../src/index.js';

/*
 * B3（docs/TAKEOVER.md）：账单、预约、行程类信号自动写入硬截止 deadline_at，
 * 让截止兜底（7/3/1 天，不依赖模型）真正覆盖到这些事。
 */

const TZ = 'Asia/Shanghai';
const logger = createLogger({ level: 'silent' });

let store: Store;
let scope: Scope;
let seq = 0;

const sms = (text: string): RawSignal => ({
  sourceId: `s${++seq}`,
  source: 'sms',
  text,
  receivedAt: '2026-09-28T02:00:00.000Z', // 上海 9-28 10:00
});

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: TZ, ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
});

const ingestor = () => new SignalIngestor({ store, logger, timezone: TZ });

describe('信号自动写入硬截止（B3）', () => {
  it('账单：还款日就是硬截止', () => {
    const r = ingestor().ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡本期账单金额人民币3,286.50元，还款日10月8日'),
    ]);
    expect(r.matters).toHaveLength(1);
    const m = store.matters.list(scope, { kind: 'bill' })[0];
    expect(m?.deadlineAt).toBe(parseUserTime('2026-10-08 20:00', TZ).toISOString());
    expect(m?.dueAt).toBe(m?.deadlineAt);
  });

  it('预约：预约时间就是硬截止', () => {
    ingestor().ingest(scope, 'd', [
      sms('【市儿童医院】您已预约成功：儿科 10月3日 上午 就诊，请携带身份证与医保卡'),
    ]);
    const m = store.matters.list(scope, { kind: 'appointment' })[0];
    expect(m?.deadlineAt).toBe(parseUserTime('2026-10-03 09:00', TZ).toISOString());
  });

  it('行程：发车时间就是硬截止', () => {
    ingestor().ingest(scope, 'd', [
      sms(
        '【铁路客服】订单E123456789，张三您已购10月8日G1234次北京南08:10开，7车12F号，检票口：B12',
      ),
    ]);
    const m = store.matters.list(scope, { kind: 'trip' })[0];
    expect(m?.deadlineAt).toBe(parseUserTime('2026-10-08 08:10', TZ).toISOString());
  });

  it('合并信号时只补空：管家或主人改过的截止不被覆盖', () => {
    const ing = ingestor();
    ing.ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡本期账单金额人民币3,286.50元，还款日10月8日'),
    ]);
    const m = store.matters.list(scope, { kind: 'bill' })[0]!;
    // 管家把截止提前（例如要提前 3 天筹钱）
    store.matters.patchLedger(scope, m.id, { deadlineAt: '2026-10-01T00:00:00.000Z' });
    // 同一件事的另一条信号（同一发卡行、尾号、还款日）
    ing.ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡本期应还款 3,286.50 元，到期还款日 10月8日'),
    ]);
    const after = store.matters.get(scope, m.id);
    expect(after?.deadlineAt).toBe('2026-10-01T00:00:00.000Z');
  });

  it('没有明确日期的信号不写硬截止', () => {
    ingestor().ingest(scope, 'd', [sms('【菜鸟驿站】您的快递已到丰巢柜，取件码 8-3-4002')]);
    const m = store.matters.list(scope, { kind: 'parcel' })[0];
    expect(m).toBeDefined();
    expect(m?.deadlineAt).toBeNull();
  });
});

describe('账本推进的撤销（matter_ledger）', () => {
  it('恢复推进前的负责人、阶段与等待对象', () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: 'x', fields: {} });
    store.matters.patchLedger(scope, matter.id, { phase: 'waiting', waitingOn: '保险公司' });
    const entry = store.journal.add(scope, {
      actor: 'engine:test',
      kind: 'matter.progress',
      summary: '交接：x → 管家',
      matterId: matter.id,
      undo: {
        type: 'matter_ledger',
        matterId: matter.id,
        before: { assignee: null, phase: 'waiting', waitingOn: '保险公司' },
      },
    });
    store.matters.patchLedger(scope, matter.id, {
      assignee: 'steward',
      phase: 'active',
      waitingOn: null,
    });
    const r = undoJournalEntry(store, scope, entry.id);
    expect(r.ok).toBe(true);
    const m = store.matters.get(scope, matter.id)!;
    expect(m.assignee).toBeNull();
    expect(m.phase).toBe('waiting');
    expect(m.waitingOn).toBe('保险公司');
  });

  it('只能撤销一次；坏 phase 数据不破坏撤销', () => {
    const { matter } = store.matters.upsert(scope, { kind: 'todo', title: 'x', fields: {} });
    const entry = store.journal.add(scope, {
      kind: 'matter.progress',
      summary: '推进',
      matterId: matter.id,
      undo: {
        type: 'matter_ledger',
        matterId: matter.id,
        before: { phase: '不合法的阶段', assignee: null },
      },
    });
    expect(undoJournalEntry(store, scope, entry.id).ok).toBe(true);
    expect(undoJournalEntry(store, scope, entry.id)).toEqual({
      ok: false,
      reason: 'already_undone',
    });
    expect(store.matters.get(scope, matter.id)?.phase).toBe('active');
  });
});
