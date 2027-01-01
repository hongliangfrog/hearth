import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { CapabilityRegistry, GoalService, parseCharter } from '@hearth/goals';
import type { Notifier } from '@hearth/notify';
import type { RawSignal } from '@hearth/signals';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import {
  InsightEngine,
  ProactiveEngine,
  RhythmPlanner,
  SignalIngestor,
  buildBriefing,
} from '../src/index.js';

/* docs/BUTLER_UPGRADE.md：节奏、洞察、管家日志、随手交给管家、稍后提醒 */

const TZ = 'Asia/Shanghai';
const charter = parseCharter(
  readFileSync(resolve(import.meta.dirname, '../../../config/goals.example.yaml'), 'utf8'),
);
const logger = createLogger({ level: 'silent' });

let store: Store;
let scope: Scope;
let now: Date;
let engine: ProactiveEngine;
let ingestor: SignalIngestor;
let insights: InsightEngine;
let rhythm: RhythmPlanner;
let seq = 0;

const clock = () => now;
const sms = (text: string, at = now): RawSignal => ({
  sourceId: `u${++seq}`,
  source: 'sms',
  text,
  receivedAt: at.toISOString(),
});
/** 上海本地时间 → Date */
const local = (s: string) => new Date(`${s}+08:00`);

beforeEach(() => {
  const db = openDatabase(':memory:');
  store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: TZ, ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
  now = local('2026-09-28T10:00:00'); // 周一
  const notifier: Notifier = { send: () => Promise.resolve(true) };
  const goals = new GoalService(
    charter,
    new CapabilityRegistry({ get: (id) => store.capabilityScores.get(id) }),
    { get: (id) => store.goalOverrides.get(household.id, id) },
  );
  engine = new ProactiveEngine({ store, notifier, logger, now: clock, goals }, { timezone: TZ });
  insights = new InsightEngine(
    { store, now: clock, goalFor: (id) => goals.get(id)?.id },
    { timezone: TZ },
  );
  rhythm = new RhythmPlanner(
    { store, now: clock, goals: { focus: () => goals.focus() } },
    { timezone: TZ },
  );
  ingestor = new SignalIngestor({
    store,
    logger,
    timezone: TZ,
    now: clock,
    onMatter: (s, m) => engine.plan(s, m),
    onPayment: (s, p) => engine.onPayment(s, p),
    onTxn: (s, t) => insights.onTxn(s, t),
  });
});

const nudges = (category: string) =>
  store.db.prepare('SELECT * FROM nudge WHERE category = ?').all(category) as Array<{
    id: string;
    title: string;
    body: string;
    tier: string;
    not_before: string;
    status: string;
  }>;

describe('管家日志', () => {
  it('记账、识别事务、自动结案都会留痕；简报带“昨天帮你做了什么”', () => {
    ingestor.ingest(scope, 'd', [
      sms('【工商银行】您尾号5678卡在美团外卖消费人民币45.80元'),
      sms('【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件'),
    ]);
    const kinds = store.journal
      .list(scope, new Date(now.getTime() - 3_600_000), new Date(now.getTime() + 1000))
      .map((e) => e.kind);
    expect(kinds).toEqual(expect.arrayContaining(['txn.recorded', 'matter.created']));

    // 第二天看简报
    now = local('2026-09-29T08:00:00');
    const b = buildBriefing(store, scope, TZ, now);
    expect(b.yesterday?.summary).toBe('昨天帮你记了 1 笔账、跟进了 1 件新的事');
  });
});

describe('洞察', () => {
  it('同一商户同一金额 10 分钟内扣两次：立即提醒疑似重复扣款，只提醒一次', () => {
    ingestor.ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡在京东商城消费人民币299.00元'),
    ]);
    expect(nudges('insight.duplicate_charge')).toHaveLength(0);
    ingestor.ingest(scope, 'd', [
      sms(
        '【招商银行】您尾号1234的信用卡在京东商城消费人民币299.00元',
        new Date(now.getTime() + 3 * 60_000),
      ),
    ]);
    ingestor.ingest(scope, 'd', [
      sms(
        '【招商银行】您尾号1234的信用卡在京东商城消费人民币299.00元',
        new Date(now.getTime() + 5 * 60_000),
      ),
    ]);
    const list = nudges('insight.duplicate_charge');
    expect(list).toHaveLength(1);
    expect(list[0]?.tier).toBe('now');
    expect(list[0]?.title).toContain('京东商城');
  });

  it('某类别本周支出远高于过去 4 周周均：进简报', () => {
    // 过去 4 周每周外卖 100 元
    for (let w = 1; w <= 4; w++) {
      store.finance.addFromSignal(scope, {
        direction: 'out',
        amount: 100,
        merchant: '美团外卖',
        category: '餐饮',
        occurredAt: new Date(now.getTime() - (w * 7 + 1) * 86_400_000).toISOString(),
      });
    }
    // 本周 450 元
    store.finance.addFromSignal(scope, {
      direction: 'out',
      amount: 450,
      merchant: '美团外卖',
      category: '餐饮',
      occurredAt: new Date(now.getTime() - 86_400_000).toISOString(),
    });
    expect(insights.scanSpending(scope)).toBe(1);
    expect(insights.scanSpending(scope)).toBe(0); // 同一周不重复
    const n = nudges('insight.spending_spike')[0];
    expect(n?.tier).toBe('digest');
    expect(n?.body).toContain('4.5 倍');
  });
});

describe('节奏', () => {
  it('早安简报：07:45 后生成，只列今天要处理的；没有事就不打扰', () => {
    now = local('2026-09-28T07:50:00');
    expect(rhythm.tick([scope])).toBe(0);

    ingestor.ingest(scope, 'd', [
      sms('【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件'),
    ]);
    expect(rhythm.tick([scope])).toBe(1);
    expect(rhythm.tick([scope])).toBe(0); // 一天一次
    const m = nudges('rhythm.morning')[0];
    expect(m?.title).toBe('早安，今天有 1 件事');
    expect(m?.body).toContain('取快递');
  });

  it('深夜不补发早安', () => {
    ingestor.ingest(scope, 'd', [sms('【菜鸟驿站】您的包裹已到达幸福里菜鸟驿站，取件码 1-1-1111')]);
    now = local('2026-09-28T12:00:00');
    rhythm.tick([scope]);
    expect(nudges('rhythm.morning')).toHaveLength(0);
  });

  it('晚间汇报：汇总今天管家做的事和明天要注意的', () => {
    ingestor.ingest(scope, 'd', [
      sms('【工商银行】您尾号5678卡在美团外卖消费人民币45.80元'),
      sms(
        '【铁路客服】订单E123456789，张三您已购9月29日G1234次北京南08:10开，7车12F号，检票口：B12',
      ),
    ]);
    now = local('2026-09-28T21:05:00');
    rhythm.tick([scope]);
    const e = nudges('rhythm.evening')[0];
    expect(e?.tier).toBe('digest');
    expect(e?.body).toContain('今天帮你记了 1 笔账');
    expect(e?.body).toContain('明天：');
  });

  it('周报：周日 20:00 生成，含支出与下周到期', () => {
    now = local('2026-10-04T20:10:00'); // 周日
    store.finance.addFromSignal(scope, {
      direction: 'out',
      amount: 1234,
      merchant: '超市',
      category: '购物',
      occurredAt: new Date(now.getTime() - 86_400_000).toISOString(),
    });
    expect(rhythm.tick([scope])).toBeGreaterThanOrEqual(1);
    const w = nudges('rhythm.weekly')[0];
    expect(w?.title).toBe('本周回顾');
    expect(w?.body).toContain('支出 ¥1,234');
  });

  it('“别再提醒这类”对节奏同样生效', () => {
    store.feedback.add(scope, { category: 'rhythm.evening', verdict: 'mute' });
    store.journal.add(scope, { kind: 'txn.recorded', summary: 'x' });
    now = local('2026-09-28T21:05:00');
    rhythm.tick([scope]);
    expect(nudges('rhythm.evening')).toHaveLength(0);
  });
});

describe('随手交给管家', () => {
  it('能识别的照常处理；识别不了的变成待办；验证码丢弃', () => {
    expect(
      ingestor.capture(scope, 'd', {
        text: '【菜鸟驿站】您的包裹已到达幸福里菜鸟驿站，取件码 5-5-5555',
        source: 'share',
      }).kind,
    ).toBe('parcel');

    // 抽得出“过了就出事”的日期：存成 bill 并写硬截止，回话里的 kind 与库里一致
    const fee = ingestor.capture(scope, 'd', {
      text: '各位家长：本周五前请在小程序缴纳研学费 380 元，逾期视为放弃',
      source: 'share',
    });
    expect(fee.kind).toBe('bill');
    const stored = store.matters.get(scope, fee.matter!.id)!;
    expect(stored.kind).toBe('bill');
    expect(stored.title).toContain('学校费用');
    expect(stored.deadlineAt).not.toBeNull();

    // 什么规则都没匹上的文字：不能丢，要变成一条待办
    const todo = ingestor.capture(scope, 'd', {
      text: '阳台的灯好像忘关了，回去看一眼',
      source: 'share',
    });
    expect(todo.kind).toBe('todo');
    expect(store.matters.list(scope, { kind: 'todo' })[0]?.title).toContain('阳台的灯');

    expect(
      ingestor.capture(scope, 'd', { text: '【淘宝】验证码 482913，请勿泄露', source: 'share' })
        .kind,
    ).toBe('dropped');
    expect(
      ingestor.capture(scope, 'd', {
        text: '【工商银行】您尾号5678卡在美团外卖消费人民币45.80元',
        source: 'share',
      }).kind,
    ).toBe('payment');
  });
});

describe('稍后提醒', () => {
  it('今晚 = 20:00；落在免打扰时段的顺延到早上；已投放的会重新投放', async () => {
    expect(engine.snoozeUntil('tonight').toISOString()).toBe(
      local('2026-09-28T20:00:00').toISOString(),
    );
    expect(engine.snoozeUntil('tomorrow').toISOString()).toBe(
      local('2026-09-29T07:30:00').toISOString(),
    );
    now = local('2026-09-28T22:00:00');
    expect(engine.snoozeUntil('1h').toISOString()).toBe(local('2026-09-29T07:30:00').toISOString());

    now = local('2026-09-28T10:00:00');
    ingestor.ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡在苹果商店消费人民币3,000.00元'),
    ]);
    await engine.deliverDue();
    const n = nudges('payment.large')[0];
    expect(n?.status).toBe('delivered');
    store.nudges.snooze(scope, n?.id ?? '', engine.snoozeUntil('1h'));
    expect(nudges('payment.large')[0]?.status).toBe('pending');
    now = local('2026-09-28T11:01:00');
    expect(await engine.deliverDue()).toBe(1);
  });
});
