/**
 * R06 M0 / A-P0-6：提醒推送时序（对应 docs/MANUAL.md「提醒为什么能准时响」）。
 *
 * 验的是这三件事，一条链子跑通：
 *   ① 服务端落库（新建 / 修改 / 删除提醒）→ 立刻发 `reminders` 事件 → SSE 叫手机重拉；
 *   ② `GET /api/v1/mirror` 每次都现算，不做缓存，所以拉到的永远是最新时刻（改时间＝换键，撤旧排新）；
 *   ③ 调度器推送成功后：单次提醒只标记、重复提醒推进到下一次——推了时刻就补发一次事件。
 *      推送失败（没通道、断网）时什么都不做，下一轮重试，绝不把"没送达"记成"已通知"。
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { ReminderScheduler } from '@hearth/gateway';
import type { Notifier } from '@hearth/notify';
import { storeEvents } from '@hearth/store';
import { startFakeUpstream, startHearth } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('好的');
  cloud = await startFakeUpstream('好的');
  t = await startHearth({ home, cloud });
});

afterAll(async () => {
  await t.close();
  await home.close();
  await cloud.close();
});

const api = (method: 'GET' | 'POST' | 'PATCH', url: string, payload?: unknown) =>
  t.app.inject({
    method,
    url,
    headers: {
      authorization: `Bearer ${t.deviceToken}`,
      ...(payload !== undefined ? { 'content-type': 'application/json' } : {}),
    },
    payload: payload as Record<string, unknown> | undefined,
  });

const scope = () => ({ householdId: t.householdId, memberId: t.ownerId });

/** 记下收到过的提醒事件（等价于手机上的 SSE 订阅者）。 */
function watchReminders(): { types: string[]; off: () => void } {
  const box: { types: string[]; off: () => void } = { types: [], off: () => undefined };
  box.off = storeEvents.subscribe(t.householdId, t.ownerId, (e) => {
    box.types.push(e.type);
  });
  return box;
}

/** 假的推送通道：只记录，不外发。succeed=false 模拟没配通道 / 断网。 */
function fakeNotifier(succeed = true): Notifier & { titles: string[] } {
  const titles: string[] = [];
  return {
    titles,
    send(_memberId: string, n: { title: string }): Promise<boolean> {
      titles.push(n.title);
      return Promise.resolve(succeed);
    },
  };
}

/** 手工装一个调度器：时间和通道都要可控，不用真的等 interval。 */
function scheduler(notifier: Notifier, now: Date): ReminderScheduler {
  return new ReminderScheduler({
    store: t.ctx.store,
    notifier,
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
    intervalMs: 60_000,
    now: () => now,
  });
}

const mirrorKeys = async (): Promise<string[]> => {
  const res = await api('GET', '/api/v1/mirror');
  const body = res.json() as { items: Array<{ key: string }> };
  return body.items.map((i) => i.key);
};

const keyOf = (id: string, dueAtIso: string): string => `rem:${id}:${Date.parse(dueAtIso)}`;

/** N 天后的本地时间 'YYYY-MM-DD HH:MM'（不写死日期：写死的日期过了就会变成「过期提醒」，测试随日历失败） */
const future = (days: number, hhmm: string): string => {
  const d = new Date(Date.now() + days * 86_400_000);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${hhmm}`;
};

describe('提醒推送时序（A-P0-6）', () => {
  it('新建提醒：事件立刻发，镜像清单当场就有那一条', async () => {
    const w = watchReminders();
    const res = await api('POST', '/api/v1/reminders', {
      title: '给妈妈打电话',
      due: future(3, '09:00'),
      repeat: 'none',
    });
    expect(res.statusCode).toBe(201);
    const reminder = res.json() as { id: string; dueAt: string };
    expect(w.types.filter((x) => x === 'reminders')).toHaveLength(1);
    expect(await mirrorKeys()).toContain(keyOf(reminder.id, reminder.dueAt));
    w.off();
  });

  it('改时间：旧键从清单里消失、新键出现（手机据此撤旧排新）', async () => {
    const res = await api('POST', '/api/v1/reminders', {
      title: '取快递',
      due: future(4, '10:00'),
      repeat: 'none',
    });
    const created = res.json() as { id: string; dueAt: string };
    const oldKey = keyOf(created.id, created.dueAt);
    expect(await mirrorKeys()).toContain(oldKey);

    const w = watchReminders();
    const patched = await api('PATCH', `/api/v1/reminders/${created.id}`, { snoozeMinutes: 90 });
    expect(patched.statusCode).toBe(200);
    const moved = patched.json() as { dueAt: string };
    expect(moved.dueAt).not.toBe(created.dueAt);
    expect(w.types).toContain('reminders');

    const keys = await mirrorKeys();
    expect(keys).toContain(keyOf(created.id, moved.dueAt));
    expect(keys).not.toContain(oldKey);
    w.off();
  });

  it('取消 / 删除提醒：都发事件，清单里不再排它', async () => {
    const res = await api('POST', '/api/v1/reminders', {
      title: '关掉烤箱',
      due: future(5, '18:30'),
      repeat: 'none',
    });
    const a = res.json() as { id: string; dueAt: string };
    const b = (await api('POST', '/api/v1/reminders', {
      title: '删掉的试探',
      due: future(5, '19:30'),
      repeat: 'none',
    })).json() as { id: string; dueAt: string };
    expect(await mirrorKeys()).toContain(keyOf(a.id, a.dueAt));

    const w = watchReminders();
    // 通知上的「完成/取消」走 PATCH：状态一改也要发事件，否则手机上那个闹钟撤不掉
    const cancelled = await api('PATCH', `/api/v1/reminders/${a.id}`, { status: 'cancelled' });
    expect(cancelled.statusCode).toBe(200);
    expect(w.types).toContain('reminders');
    expect(await mirrorKeys()).not.toContain(keyOf(a.id, a.dueAt));

    // 直接删（repo.delete）同样要发事件
    t.ctx.store.reminders.delete(scope(), b.id);
    expect(w.types.filter((x) => x === 'reminders')).toHaveLength(2);
    expect(await mirrorKeys()).not.toContain(keyOf(b.id, b.dueAt));
    w.off();
  });

  it('重复提醒：推送成功后推进到下一次，并补发一次事件让手机重排闹钟', async () => {
    const first = new Date(Date.now() - 120_000);
    const reminder = t.ctx.store.reminders.create(scope(), {
      title: '浇花',
      dueAt: first,
      repeat: 'daily',
    });
    const before = keyOf(reminder.id, reminder.dueAt);
    // 到点后 5 分钟宽限期内仍然下发（需求 15.5 的补响窗口），手机才能发现这一声漏了
    expect(await mirrorKeys()).toContain(before);

    const w = watchReminders();
    const notifier = fakeNotifier(true);
    await scheduler(notifier, new Date()).tick();
    expect(notifier.titles).toContain('提醒：浇花');

    const after = t.ctx.store.reminders.get(scope(), reminder.id);
    if (!after) throw new Error('测试前提不成立：提醒不见了');
    expect(Date.parse(after.dueAt)).toBeGreaterThan(Date.now());
    expect(after.notifiedAt).toBeNull(); // 下一次还要再提醒
    expect(w.types.filter((x) => x === 'reminders')).toEqual(['reminders']); // 时刻变了，只叫一次
    expect(await mirrorKeys()).toContain(keyOf(reminder.id, after.dueAt));
    expect(await mirrorKeys()).not.toContain(before); // 旧键彻底消失
    w.off();
  });

  it('单次提醒：推送成功只标记已通知，不动时刻、不多发事件', async () => {
    const dueAt = new Date(Date.now() - 60_000);
    const reminder = t.ctx.store.reminders.create(scope(), { title: '吃药', dueAt, repeat: 'none' });
    const w = watchReminders();
    const notifier = fakeNotifier(true);
    await scheduler(notifier, new Date()).tick();
    expect(notifier.titles).toContain('提醒：吃药');
    const after = t.ctx.store.reminders.get(scope(), reminder.id);
    if (!after) throw new Error('测试前提不成立：提醒不见了');
    expect(after.dueAt).toBe(dueAt.toISOString());
    expect(after.notifiedAt).not.toBeNull();
    expect(w.types).not.toContain('reminders');
    w.off();
  });

  it('推送失败（没配通道 / 断网）：不标记、不推进、不发事件，下一轮重试', async () => {
    const dueAt = new Date(Date.now() - 60_000);
    const reminder = t.ctx.store.reminders.create(scope(), {
      title: '交房租',
      dueAt,
      repeat: 'daily',
    });
    const w = watchReminders();
    const failing = fakeNotifier(false);
    await scheduler(failing, new Date()).tick();
    expect(failing.titles).toContain('提醒：交房租'); // 试过了
    const after = t.ctx.store.reminders.get(scope(), reminder.id);
    if (!after) throw new Error('测试前提不成立：提醒不见了');
    expect(after.notifiedAt).toBeNull();
    expect(after.dueAt).toBe(dueAt.toISOString());
    expect(w.types).not.toContain('reminders');

    // 通道恢复后同一轮就能补上
    const ok = fakeNotifier(true);
    await scheduler(ok, new Date()).tick();
    expect(ok.titles).toContain('提醒：交房租');
    w.off();
  });

  it('清单每次现算：中途新增的提醒，下一次 GET 一定看得见（不靠缓存）', async () => {
    const before = await api('GET', '/api/v1/mirror');
    const countBefore = (before.json() as { items: unknown[] }).items.length;
    await api('POST', '/api/v1/reminders', { title: '倒垃圾', due: future(8, '20:00'), repeat: 'none' });
    await api('POST', '/api/v1/reminders', { title: '量血压', due: future(9, '08:00'), repeat: 'none' });
    const after = await api('GET', '/api/v1/mirror');
    const items = (after.json() as { items: Array<{ key: string; title: string }> }).items;
    expect(items.length).toBe(countBefore + 2);
    expect(items.map((i) => i.title)).toContain('倒垃圾');
    expect(items.map((i) => i.title)).toContain('量血压');
  });
});
