/**
 * R06 M0 / A-P0-1、A-P0-4：v21 迁移落库后的列与索引，以及中断任务的重排语义。
 * 单测都用 :memory: 库（迁移在 openDatabase 时自动跑完），不需要重启服务。
 */
import { describe, expect, it } from 'vitest';
import { ALL_MIGRATIONS, createStore, openDatabase } from '@hearth/store';

const SECRET = 'test-secret-test-secret-test-secret-00';

function freshStore() {
  const db = openDatabase(':memory:');
  const store = createStore(db, SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  return { db, store, scope: { householdId: household.id, memberId: owner.id } };
}

const columns = (db: ReturnType<typeof openDatabase>, table: string): string[] =>
  db.prepare<[], { name: string }>(`PRAGMA table_info(${table})`).all().map((c) => c.name);

describe('v21 迁移', () => {
  it('已注册并且是最新一版', () => {
    const v21 = ALL_MIGRATIONS.find((m) => m.version === 21);
    expect(v21?.name).toBe('dedupe');
    expect(ALL_MIGRATIONS.at(-1)?.version).toBeGreaterThanOrEqual(21);
  });

  it('pending_action 有 dedupe_key，butler_task 有 interrupted_count（默认 0）', () => {
    const { db } = freshStore();
    expect(columns(db, 'pending_action')).toContain('dedupe_key');
    expect(columns(db, 'butler_task')).toContain('interrupted_count');
  });

  it('去重索引存在（findOpenByKey 走索引，不全表扫）', () => {
    const { db } = freshStore();
    const idx = db.prepare<[], { name: string }>("SELECT name FROM sqlite_master WHERE type = 'index'").all();
    expect(idx.map((i) => i.name)).toContain('pending_dedupe');
  });

  it('pending.create 存下语义键；不传时为 null', () => {
    const { store, scope } = freshStore();
    const withKey = store.pending.create({
      ...scope,
      engineId: 'native',
      tool: 'reminder_create',
      args: { title: '交物业费' },
      preview: '创建提醒：交物业费',
      reason: '需要你确认',
      dedupeKey: 'rem:交物业费:2026-10-15',
    });
    const noKey = store.pending.create({
      ...scope,
      engineId: 'native',
      tool: 'routine_create',
      args: { title: '周五排下周' },
      preview: '创建定时任务',
      reason: '需要你确认',
    });
    expect(withKey.dedupeKey).toBe('rem:交物业费:2026-10-15');
    expect(noKey.dedupeKey).toBeNull();
    expect(store.pending.findOpenByKey(scope.householdId, scope.memberId, 'reminder_create', 'rem:交物业费:2026-10-15')?.id).toBe(withKey.id);
  });

  it('反例：语义键不匹配、或工具不同，都不会命中别人的那条', () => {
    const { store, scope } = freshStore();
    store.pending.create({
      ...scope,
      engineId: 'native',
      tool: 'reminder_create',
      args: {},
      preview: 'p',
      reason: 'r',
      dedupeKey: 'rem:交物业费:2026-10-15',
    });
    expect(store.pending.findOpenByKey(scope.householdId, scope.memberId, 'reminder_create', 'rem:交电费:2026-10-15')).toBeUndefined();
    expect(store.pending.findOpenByKey(scope.householdId, scope.memberId, 'matter_create', 'rem:交物业费:2026-10-15')).toBeUndefined();
  });

  it('反例：同一个家里另一个成员的待确认不会被命中（身份隔离）', () => {
    const { store, scope } = freshStore();
    const second = store.members.add(scope.householdId, { name: '家人', role: 'adult' });
    store.pending.create({
      ...scope,
      engineId: 'native',
      tool: 'matter_create',
      args: {},
      preview: 'p',
      reason: 'r',
      dedupeKey: 'mat:交研学费',
    });
    expect(
      store.pending.findOpenByKey(scope.householdId, second.id, 'matter_create', 'mat:交研学费'),
    ).toBeUndefined();
  });
});

describe('中断任务自动重排（A-P0-4）', () => {
  const mkRunning = (store: ReturnType<typeof freshStore>['store'], scope: ReturnType<typeof freshStore>['scope']) => {
    const conv = store.conversations.create(scope, 'dsh', '任务会话');
    const task = store.tasks.create(scope, {
      engineId: 'dsh',
      conversationId: conv.id,
      title: '查个税变化',
      prompt: '查一下',
    });
    store.tasks.claim(task.id);
    return task.id;
  };

  it('第一次中断：running → queued，计数 +1，下一轮能被领取', () => {
    const { store, scope } = freshStore();
    const id = mkRunning(store, scope);
    expect(store.tasks.requeueInterrupted()).toBe(1);
    const t = store.tasks.get(scope, id);
    expect(t?.status).toBe('queued');
    expect(t?.error).toContain('已自动重排一次');
    expect(store.tasks.queued(5).map((q) => q.id)).toContain(id);
  });

  it('第二次中断：重排过的直接失败，不再无限重排', () => {
    const { store, scope } = freshStore();
    const id = mkRunning(store, scope);
    expect(store.tasks.requeueInterrupted()).toBe(1);
    // 重排后又被领取、再次中断
    store.tasks.claim(id);
    expect(store.tasks.requeueInterrupted()).toBe(0);
    expect(store.tasks.failInterrupted()).toBe(1);
    const t = store.tasks.get(scope, id);
    expect(t?.status).toBe('failed');
  });

  it('TaskRunner.recover 先重排再失败：只重排一次', () => {
    const { store, scope } = freshStore();
    mkRunning(store, scope);
    // 直接用 repo 复现 recover 的两步顺序，避免为测试拉起整个 TaskRunner
    const requeued = store.tasks.requeueInterrupted();
    const failed = store.tasks.failInterrupted();
    expect({ requeued, failed }).toEqual({ requeued: 1, failed: 0 });
    expect(store.tasks.requeueInterrupted()).toBe(0);
  });

  it('反例：已完成（done）的任务不受影响', () => {
    const { store, scope } = freshStore();
    const conv = store.conversations.create(scope, 'dsh', '跑完的会话');
    const task = store.tasks.create(scope, { engineId: 'dsh', conversationId: conv.id, title: 't', prompt: 'p' });
    store.tasks.claim(task.id);
    store.tasks.finish(task.id, { status: 'done', toolCalls: 1 });
    expect(store.tasks.requeueInterrupted()).toBe(0);
    expect(store.tasks.failInterrupted()).toBe(0);
    expect(store.tasks.get(scope, task.id)?.status).toBe('done');
  });
});
