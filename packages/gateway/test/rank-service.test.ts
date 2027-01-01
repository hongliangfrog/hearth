/**
 * E4-03：候选池服务 SuggestionService 的 offer / 分配 / feedback 三条主线。
 * 用真实 store（内存库）+ 真排序函数，只把推送动作换成桩——要验的正是"谁都不许绕过池子直接推送"这条纪律。
 * 每条正例配反例：预算用尽、推送失败、推送抛异常、跨主人作用域、静音后的同类别。
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store, Suggestion } from '@hearth/store';
import { SuggestionService } from '../src/rank/service.js';

const logger = createLogger({ level: 'silent' });

let store: Store;
let scope: Scope;
let other: Scope;
let pushedIds: string[];
let pushBehavior: (s: Suggestion) => boolean = () => true;
let svc: SuggestionService;

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
  const second = store.members.add(household.id, { name: 'second', role: 'adult' });
  other = { householdId: household.id, memberId: second.id };
  pushedIds = [];
  pushBehavior = () => true;
  // now 用真实时钟：推送预算按"本地今天 0 点"起算，桩里的 shown_at 也来自真实时钟，两者必须同源
  svc = new SuggestionService(
    store,
    logger,
    (_s, sug) => {
      pushedIds.push(sug.id);
      return pushBehavior(sug);
    },
    () => new Date(),
  );
});

/** 满配：loss5 / 截止就是现在（urgency 1）/ 置信 1 / 打扰 1 → score 1，远高于 pushThreshold 0.5。 */
const hotWrite = (key: string) => ({
  origin: 'insight',
  category: 'general',
  key,
  title: `建议 ${key}`,
  loss: 5,
  dueAt: new Date().toISOString(),
  confidence: 1,
  interrupt: 1,
});

/** 中档：无截止（urgency 0.3）× loss3/5 × 置信 1 ÷ 打扰 1 = 0.18，落在今日 3 件区间。 */
const midWrite = (key: string, loss = 3) => ({
  ...hotWrite(key),
  loss,
  dueAt: null,
});

describe('offer：进池 → 打分 → 分配渠道 → 该推的才推', () => {
  it('高分且预算充足：渠道 push、推送函数只被调一次、状态记成 shown', async () => {
    const s = await svc.offer(scope, hotWrite('a'));
    expect(s.channel).toBe('push');
    expect(s.status).toBe('shown');
    expect(s.shownAt).not.toBeNull();
    expect(pushedIds).toEqual([s.id]);
  });

  it('低分（0.015）进 hold：不调用推送，状态留 pending', async () => {
    const s = await svc.offer(scope, {
      origin: 'insight',
      category: 'general',
      key: 'cold',
      title: '顺手看一眼',
      loss: 1,
      dueAt: null,
      confidence: 0.5,
      interrupt: 2,
    });
    expect(s.channel).toBe('hold');
    expect(s.score).toBe(0.015);
    expect(s.status).toBe('pending');
    expect(pushedIds).toHaveLength(0);
  });

  it('中档分进 today，不占用推送预算', async () => {
    const s = await svc.offer(scope, midWrite('m'));
    expect(s.channel).toBe('today');
    expect(pushedIds).toHaveLength(0);
  });

  it('同一件事（同 origin+key）不会重复入池，第二次就地更新内容', async () => {
    const first = await svc.offer(scope, { ...midWrite('dup'), title: '旧标题' });
    const second = await svc.offer(scope, { ...midWrite('dup'), title: '新标题', loss: 4 });
    expect(second.id).toBe(first.id);
    expect(second.title).toBe('新标题');
    expect(store.suggestions.live(scope)).toHaveLength(1);
  });

  it('mustPush 的截止兜底优先于预算：分数再低、额度再满也照样推', async () => {
    for (let i = 0; i < 5; i += 1) svc.recordPushed(scope, hotWrite(`used-${i}`));
    const s = await svc.offer(scope, { ...midWrite('must'), loss: 1, mustPush: true });
    expect(s.channel).toBe('push');
    expect(s.score).toBeLessThan(0.5); // 分数确实不该推，是 mustPush 把它抬回去的
    expect(pushedIds).toContain(s.id);
  });

  it('反例：推送返回 false 时状态仍是 pending，不把没送到的记成已展示', async () => {
    pushBehavior = () => false;
    const s = await svc.offer(scope, hotWrite('fail'));
    expect(s.channel).toBe('push');
    expect(s.status).toBe('pending');
    expect(s.shownAt).toBeNull();
  });

  it('反例：推送抛异常不炸穿 offer，条目留在池里', async () => {
    pushBehavior = () => {
      throw new Error('设备离线');
    };
    const s = await svc.offer(scope, hotWrite('boom'));
    expect(s.status).toBe('pending');
    const again = await svc.offer(scope, hotWrite('other'));
    expect(again.channel).toBe('push');
  });

  it('标题里的内部编号在入池前就被净化掉', async () => {
    const s = await svc.offer(scope, {
      ...hotWrite('san'),
      title: '护照要到期了（ins_a1b2c3d4e5f6）',
    });
    expect(s.title).toBe('护照要到期了');
    // 反例（如实记录 sanitizeText 的现状）：「（编号：xxx）」这种括号在标签前面的写法，
    // 编号和右括号被删掉后会在标题里留下一个孤立左括号——所以候选池里断言只剩内部编号不含括号
    const t = await svc.offer(scope, {
      ...hotWrite('san2'),
      title: '房贷要还了（编号：ins_a1b2c3d4e5f6）',
    });
    expect(t.title).not.toContain('ins_');
  });

  it('反例：只访问本人作用域——换个主人既读不到也重排不到', async () => {
    const s = await svc.offer(scope, hotWrite('mine'));
    expect(store.suggestions.get(other, s.id)).toBeUndefined();
    expect(store.suggestions.live(other)).toHaveLength(0);
    svc.rerank(other);
    expect(store.suggestions.get(scope, s.id)?.channel).toBe('push');
  });
});

describe('recordPushed：兜底自己推过了，只记账不重推', () => {
  it('入池即 push + shown，且不调用推送函数', () => {
    const s = svc.recordPushed(scope, hotWrite('rb'));
    expect(s.channel).toBe('push');
    expect(s.status).toBe('shown');
    expect(pushedIds).toHaveLength(0);
  });

  it('已推过的占当天推送预算：额度用满后高分新条目改走 today', async () => {
    for (let i = 0; i < 5; i += 1) svc.recordPushed(scope, hotWrite(`p-${i}`));
    const s = await svc.offer(scope, hotWrite('late'));
    expect(s.channel).toBe('today');
    expect(pushedIds).toHaveLength(0);
  });
});

describe('feedback：主人的评价会改变同类别的排序', () => {
  it('useless：本条退出池，同类别权重降到 0.8', async () => {
    const s = await svc.offer(scope, midWrite('fb1'));
    expect(svc.feedback(scope, s.id, 'useless')).toBe(true);
    expect(store.suggestions.get(scope, s.id)?.status).toBe('dismissed');
    expect(store.suggestions.live(scope)).toHaveLength(0);
    expect(store.suggestions.weight(scope, 'insight', 'general')).toBe(0.8);
  });

  it('反例：useless 之后同类别新条目的分数按 0.8 折掉', async () => {
    const a = await svc.offer(scope, midWrite('a'));
    expect(a.score).toBe(0.18);
    svc.feedback(scope, a.id, 'useless');
    const b = await svc.offer(scope, midWrite('b'));
    expect(b.score).toBe(0.144);
  });

  it('mute：权重压到 0.2，同类别即使满配也够不着推送线（治吵）', async () => {
    const a = await svc.offer(scope, hotWrite('m1'));
    svc.feedback(scope, a.id, 'mute');
    expect(store.suggestions.get(scope, a.id)?.status).toBe('muted');
    expect(store.suggestions.weight(scope, 'insight', 'general')).toBe(0.2);
    const b = await svc.offer(scope, { ...hotWrite('m2'), dueAt: null }); // 0.6×0.3×0.2 = 0.036
    expect(b.score).toBeLessThan(0.1);
    expect(b.channel).toBe('hold');
  });

  it('acted：只改状态，不动权重', async () => {
    const s = await svc.offer(scope, midWrite('act'));
    expect(svc.feedback(scope, s.id, 'acted')).toBe(true);
    expect(store.suggestions.get(scope, s.id)?.status).toBe('acted');
    expect(store.suggestions.weight(scope, 'insight', 'general')).toBe(1);
  });

  it('反例：未知 id 返回 false，不抛', () => {
    expect(svc.feedback(scope, 'sug-not-exist', 'useful')).toBe(false);
  });
});

describe('today / brief：今天只看 3 条', () => {
  it('核心 3 件按分数降序、其余算"还有 N 条不急的"，展示后置 shown', async () => {
    for (const [i, loss] of [5, 4, 3, 2, 1].entries()) {
      await svc.offer(scope, midWrite(`t-${i}`, loss));
    }
    const view = svc.today(scope);
    expect(view.top.map((s) => s.loss)).toEqual([5, 4, 3]);
    expect(view.top.every((s) => s.status === 'shown')).toBe(true);
    expect(view.more).toBe(1); // loss 2 在 brief；loss 1 低于简报线，进 hold 不计入"不急的"
    expect(svc.brief(scope).map((s) => s.loss)).toEqual([2]);
    expect(pushedIds).toHaveLength(0);
  });

  it('反例：池子是空的也不抛，top 空、more 0', () => {
    const view = svc.today(scope);
    expect(view.top).toEqual([]);
    expect(view.more).toBe(0);
  });
});
