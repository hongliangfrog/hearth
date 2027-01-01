import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { CapabilityRegistry, GoalService, parseCharter } from '@hearth/goals';
import type { Notification, Notifier } from '@hearth/notify';
import type { RawSignal } from '@hearth/signals';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { ProactiveEngine, SignalIngestor, buildBriefing, buildContext } from '../src/index.js';

const TZ = 'Asia/Shanghai';
const charter = parseCharter(
  readFileSync(resolve(import.meta.dirname, '../../../config/goals.example.yaml'), 'utf8'),
);

let store: Store;
let scope: Scope;
let now: Date;
let sent: Notification[];
let engine: ProactiveEngine;
let ingestor: SignalIngestor;
let goals: GoalService;
let seq = 0;

const logger = createLogger({ level: 'silent' });
const clock = () => now;
const sms = (text: string, at = now): RawSignal => ({
  sourceId: `s${++seq}`,
  source: 'sms',
  text,
  receivedAt: at.toISOString(),
});

beforeEach(() => {
  const db = openDatabase(':memory:');
  store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: TZ, ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
  now = new Date('2026-09-28T02:00:00Z'); // 上海 周一 10:00
  sent = [];
  const notifier: Notifier = {
    send: (_m, n) => {
      sent.push(n);
      return Promise.resolve(true);
    },
  };
  goals = new GoalService(
    charter,
    new CapabilityRegistry({ get: (id) => store.capabilityScores.get(id) }),
    { get: (id) => store.goalOverrides.get(household.id, id) },
  );
  engine = new ProactiveEngine({ store, notifier, logger, now: clock, goals }, { timezone: TZ });
  ingestor = new SignalIngestor({
    store,
    logger,
    timezone: TZ,
    now: clock,
    onMatter: (s, m) => engine.plan(s, m),
    onPayment: (s, p) => engine.onPayment(s, p),
  });
});

describe('信号接入', () => {
  it('幂等：同一来源 ID 只记一次；验证码不存储', () => {
    const s = sms('【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件');
    expect(ingestor.ingest(scope, 'dev1', [s]).accepted).toBe(1);
    expect(ingestor.ingest(scope, 'dev1', [s]).duplicates).toBe(1);
    const r = ingestor.ingest(scope, 'dev1', [sms('【淘宝】验证码 123456，请勿泄露')]);
    expect(r.dropped).toBe(1);
    expect(store.signals.recent(scope).some((x) => x.text.includes('123456'))).toBe(false);
  });

  it('快递：到站 → 事务；签收 → 同一事务结案并取消推送', () => {
    ingestor.ingest(scope, 'd', [
      sms('【菜鸟驿站】您的中通包裹YT1234567890123已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件'),
    ]);
    const [m] = store.matters.list(scope);
    expect(m).toMatchObject({ kind: 'parcel', status: 'open', detail: '取件码 3-2-1045' });
    expect(store.matterGoals.goalsOf(m?.id ?? '')).toContain('time.nothing_forgotten');
    ingestor.ingest(scope, 'd', [sms('【中通快递】您的快件 YT1234567890123 已签收，感谢使用')]);
    expect(store.matters.list(scope)).toHaveLength(0);
    expect(store.matters.list(scope, { status: 'done' })).toHaveLength(1);
    expect(store.nudges.active(scope, new Date(now.getTime() + 12 * 3_600_000))).toHaveLength(0);
  });

  it('动账：自动记账并分类；还款成功关闭账单', () => {
    ingestor.ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡本期账单金额人民币3,286.50元，还款日10月8日'),
      sms('【工商银行】您尾号5678卡9月28日12:30在美团外卖消费人民币45.80元，余额12,345.67元'),
    ]);
    expect(store.matters.list(scope, { kind: 'bill' })).toHaveLength(1);
    const s = store.finance.summary(scope, new Date('2026-09-01'), new Date('2026-10-01'));
    expect(s.byCategory[0]).toMatchObject({ category: '餐饮', amount: 45.8 });
    ingestor.ingest(scope, 'd', [sms('【招商银行】您尾号1234的信用卡还款成功，金额3,286.50元')]);
    expect(store.matters.list(scope, { kind: 'bill' })).toHaveLength(0);
  });
});

describe('主动引擎', () => {
  it('账单：提前 3 天进简报，前一天 20:00 推送，并带打开银行 App 的动作', async () => {
    ingestor.ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡本期账单金额人民币3,286.50元，还款日10月8日'),
    ]);
    // 10 月 7 日 20:00 上海 = 12:00Z
    now = new Date('2026-10-07T12:00:00Z');
    expect(await engine.deliverDue()).toBe(1);
    expect(sent[0]?.title).toContain('明天是招商银行还款日');
    const b = buildBriefing(store, scope, TZ, now);
    const item = b.items.find((i) => i.kind === 'bill');
    expect(item?.actions.map((a) => a.type)).toEqual(['open_app', 'matter_done']);
  });

  it('免打扰时段顺延到 07:30', async () => {
    ingestor.ingest(scope, 'd', [
      sms('【招商银行】您尾号1234的信用卡本期账单金额人民币100.00元，还款日9月29日'),
    ]);
    now = new Date('2026-09-28T15:00:00Z'); // 23:00 上海
    // 计划在 28 日 20:00；此刻处于免打扰
    expect(await engine.deliverDue()).toBe(0);
    now = new Date('2026-09-28T23:30:00Z'); // 07:30 上海
    expect(await engine.deliverDue()).toBe(1);
  });

  it('每日推送上限：超出后降为简报', async () => {
    // 推送由接入时的引擎规划；投放用上限为 1 的引擎
    const limited = new ProactiveEngine(
      {
        store,
        notifier: { send: (_m, n) => (sent.push(n), Promise.resolve(true)) },
        logger,
        now: clock,
        goals,
      },
      { timezone: TZ, dailyLimit: 1 },
    );
    ingestor.ingest(scope, 'd', [
      sms('【建设银行】您尾号1111的信用卡本期应还款 100.00 元，到期还款日 9月30日'),
      sms('【工商银行】您尾号2222的信用卡本期应还款 200.00 元，到期还款日 9月30日'),
    ]);
    now = new Date('2026-09-29T12:30:00Z'); // 29 日 20:30：两条 bill.due 都已到点
    expect(await limited.deliverDue()).toBe(1);
    const tiers = store.db
      .prepare("SELECT tier FROM nudge WHERE category = 'bill.due' ORDER BY tier")
      .all() as Array<{ tier: string }>;
    expect(tiers.map((t) => t.tier)).toEqual(['digest', 'now']);
  });

  it('到家时提前提醒取快递', () => {
    ingestor.ingest(scope, 'd', [
      sms('【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件'),
    ]);
    expect(store.nudges.due(now)).toHaveLength(0); // 原计划 18:30
    expect(engine.onPresence(scope, true)).toBe(1);
    expect(store.nudges.due(now).map((n) => n.category)).toEqual(['parcel.pickup']);
  });

  it('大额支出立即推送；同一信号不会重复', async () => {
    const s = sms('【工商银行】您尾号5678卡9月28日在某某电器消费人民币5,999.00元');
    ingestor.ingest(scope, 'd', [s]);
    await engine.deliverDue();
    expect(sent.map((n) => n.title)).toEqual(['一笔大额支出：¥5,999.00']);
  });

  it('“别再提醒”后不再生成该类推送', () => {
    store.feedback.add(scope, { category: 'parcel.pickup', verdict: 'mute' });
    ingestor.ingest(scope, 'd', [sms('【丰巢】您的顺丰快递已存入丰巢柜，取件码 88321456')]);
    engine.onPresence(scope, true);
    expect(store.nudges.due(now)).toHaveLength(0);
  });

  it('只关联到守望目标的事务：非紧急推送降为简报', () => {
    store.goalOverrides.set(scope.householdId, 'time.nothing_forgotten', 'watch', 'test');
    ingestor.ingest(scope, 'd', [
      sms('【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件'),
    ]);
    const n = store.db.prepare("SELECT tier FROM nudge WHERE category = 'parcel.pickup'").get() as {
      tier: string;
    };
    expect(n.tier).toBe('digest');
  });
});

describe('简报与情境', () => {
  it('简报按紧急程度排序并附支出概况', () => {
    ingestor.ingest(scope, 'd', [
      sms('【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件'),
      sms('【招商银行】您尾号1234的信用卡本期账单金额人民币3,286.50元，还款日10月8日'),
      sms('【工商银行】您尾号5678卡在美团外卖消费人民币45.80元'),
    ]);
    const b = buildBriefing(store, scope, TZ, now);
    expect(b.items[0]?.kind).toBe('parcel');
    expect(b.headline).toMatch(/2 件事/);
    expect(b.spending?.weekOut).toBe(45.8);
  });

  it('情境快照包含重点目标、进行中的事和相关记忆，并带私有标记', () => {
    store.memories.save(scope, { content: '老婆对芒果过敏' });
    ingestor.ingest(scope, 'd', [
      sms('【菜鸟驿站】您的中通包裹已到达幸福里菜鸟驿站，请凭取件码3-2-1045取件'),
    ]);
    const ctx = buildContext(store, scope, TZ, '芒果', undefined, now, goals.focus());
    expect(ctx).toContain('[hearth:private]');
    expect(ctx).toContain('不错过任何还款日');
    expect(ctx).toContain('取件码 3-2-1045');
    expect(ctx).toContain('芒果过敏');
  });
});
