/**
 * R06 M0 / A-P0-3：存量重复待确认清单。
 * 重点验证两件事：① 迁移前（没有 dedupe_key 列）的老库也能读出来；② 全程只读，绝不会把库升级。
 */
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { createStore, openDatabase, openReadonlyDatabase, openSqlite } from '@hearth/store';
import type { Db } from '@hearth/store';
import { findDupes, readPendingRows, renderDupes, scanDupes } from '../src/pending-dupes.js';

const SECRET = 'test-secret-test-secret-test-secret-00';
const dirs: string[] = [];

function tmpFile(name: string): string {
  const dir = mkdtempSync(join(tmpdir(), 'hearth-dupes-'));
  dirs.push(dir);
  return join(dir, name);
}

afterEach(() => {
  for (const dir of dirs.splice(0)) rmSync(dir, { recursive: true, force: true });
});

/** 迁完 v21 的库：有 dedupe_key 列。 */
function migratedDb(path: string) {
  const db = openDatabase(path);
  const store = createStore(db, SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  return { db, store, household, owner };
}

/** 停在 v20 的老库：手写建表，pending_action 里根本没有 dedupe_key 这一列。 */
function legacyDb(path: string): Db {
  const db = openSqlite(path);
  db.exec(`
    CREATE TABLE household (id TEXT PRIMARY KEY, name TEXT NOT NULL, timezone TEXT NOT NULL, created_at TEXT NOT NULL);
    CREATE TABLE member (id TEXT PRIMARY KEY, household_id TEXT NOT NULL, name TEXT NOT NULL, role TEXT NOT NULL, created_at TEXT NOT NULL);
    CREATE TABLE pending_action (
      id TEXT PRIMARY KEY, household_id TEXT NOT NULL, member_id TEXT NOT NULL, engine_id TEXT,
      tool TEXT NOT NULL, args_json TEXT NOT NULL, preview TEXT NOT NULL, reason TEXT NOT NULL,
      status TEXT NOT NULL, result_json TEXT, created_at TEXT NOT NULL, expires_at TEXT NOT NULL, decided_at TEXT
    );
  `);
  const at = (n: number) => new Date(Date.now() + n * 60_000).toISOString();
  db.prepare('INSERT INTO household VALUES (?, ?, ?, ?)').run('hh', '老库之家', 'Asia/Shanghai', at(0));
  db.prepare('INSERT INTO member VALUES (?, ?, ?, ?, ?)').run('m1', 'hh', '主人', 'admin', at(0));
  db.prepare('INSERT INTO member VALUES (?, ?, ?, ?, ?)').run('m2', 'hh', '家人', 'adult', at(0));
  return db;
}

/** 往老库里塞一条待确认（不传语义键，存量行本来就没有）。 */
function legacyPending(
  db: Db,
  input: { id: string; memberId?: string; tool: string; args: unknown; preview: string; hours?: number },
): void {
  const base = Date.now();
  db.prepare(
    `INSERT INTO pending_action (id, household_id, member_id, engine_id, tool, args_json, preview, reason, status, result_json, created_at, expires_at, decided_at)
     VALUES (?, 'hh', ?, NULL, ?, ?, ?, '需要你确认', 'pending', NULL, ?, ?, NULL)`,
  ).run(
    input.id,
    input.memberId ?? 'm1',
    input.tool,
    JSON.stringify(input.args),
    input.preview,
    new Date(base).toISOString(),
    new Date(base + (input.hours ?? 24) * 3600_000).toISOString(),
  );
}

const zoneOf = (householdId: string) => (householdId === 'hh2' ? 'UTC' : 'Asia/Shanghai');
const NAMES = new Map([
  ['m1', '主人'],
  ['m2', '家人'],
]);

describe('存量重复待确认清单', () => {
  it('老库（还没有 dedupe_key 列）也能算出重复组', () => {
    const db = legacyDb(tmpFile('legacy.db'));
    legacyPending(db, { id: 'pa_1', tool: 'reminder_create', args: { title: '给妈妈打电话', due: '2026-10-15 09:00' }, preview: '创建提醒：给妈妈打电话' });
    legacyPending(db, { id: 'pa_2', tool: 'reminder_create', args: { title: '给 妈妈打电话！', due: '2026-10-15 09:00' }, preview: '创建提醒：给 妈妈打电话！' });
    legacyPending(db, { id: 'pa_3', tool: 'reminder_create', args: { title: '给　妈妈 打 电话！', due: '2026-10-15 09:00' }, preview: '创建提醒：给　妈妈 打 电话！' });

    const report = scanDupes(db);
    expect(report.dedupeColumn).toBe(false);
    expect(report.pendingCount).toBe(3);
    expect(report.groups).toHaveLength(1);
    expect(report.groups[0]?.items.map((i) => i.id)).toEqual(['pa_1', 'pa_2', 'pa_3']);
    expect(report.groups[0]?.memberName).toBe('主人');
    expect(report.groups[0]?.key).toContain('给妈妈打电话');
    db.close();
  });

  it('迁移后的库优先用存下来的语义键，键和参数写法不一致也认得出', () => {
    const { db, store, household, owner } = migratedDb(tmpFile('v21.db'));
    const scope = { householdId: household.id, memberId: owner.id };
    const mk = (tool: string, args: Record<string, unknown>, preview: string, dedupeKey?: string) =>
      store.pending.create({ ...scope, engineId: 'native', tool, args, preview, reason: '需要你确认', dedupeKey });
    const a = mk('memory_save', { content: '女儿对花生过敏' }, '记住：女儿对花生过敏', 'mem:手工口径');
    const b = mk('memory_save', { content: '完全不同的内容' }, '记住：完全不同的内容', 'mem:手工口径');
    mk('memory_save', { content: '女儿对花生过敏' }, '记住：女儿对花生过敏');

    const report = scanDupes(db);
    expect(report.dedupeColumn).toBe(true);
    // 前两条共享同一个存储键 → 一组；第三条没有键，按参数现算，单独一条不成组
    expect(report.groups).toHaveLength(1);
    expect(report.groups[0]?.items.map((i) => i.id)).toEqual([a.id, b.id]);
    db.close();
  });

  it('不做去重的工具（如定时任务）不参与分组，只报条数', () => {
    const db = legacyDb(tmpFile('skip.db'));
    legacyPending(db, { id: 'pa_1', tool: 'routine_create', args: { title: '周五排下周' }, preview: '创建定时任务' });
    legacyPending(db, { id: 'pa_2', tool: 'routine_create', args: { title: '周五排下周' }, preview: '创建定时任务' });
    const report = scanDupes(db);
    expect(report.skipped).toBe(2);
    expect(report.groups).toHaveLength(0);
    expect(renderDupes(report, 'x.db')).toContain('没有重复的待确认');
    db.close();
  });

  it('反例：不同成员、不同工具、不同日期都不算重复', () => {
    const db = legacyDb(tmpFile('diff.db'));
    const args = { title: '交物业费', due: '2026-10-15 09:00' };
    legacyPending(db, { id: 'pa_1', tool: 'reminder_create', args, preview: 'P1' });
    legacyPending(db, { id: 'pa_2', tool: 'reminder_create', args, preview: 'P2', memberId: 'm2' });
    legacyPending(db, { id: 'pa_3', tool: 'matter_create', args, preview: 'P3' });
    legacyPending(db, { id: 'pa_4', tool: 'reminder_create', args: { ...args, due: '2026-10-16 09:00' }, preview: 'P4' });
    const report = scanDupes(db);
    expect(report.groups).toHaveLength(0);
    expect(report.pendingCount).toBe(4);
    db.close();
  });

  it('已过期、已批准的都排除在外', () => {
    const db = legacyDb(tmpFile('closed.db'));
    legacyPending(db, { id: 'pa_1', tool: 'reminder_create', args: { title: '复诊', due: '2026-10-20' }, preview: 'P1' });
    legacyPending(db, { id: 'pa_2', tool: 'reminder_create', args: { title: '复诊', due: '2026-10-20' }, preview: 'P2' });
    legacyPending(db, { id: 'pa_3', tool: 'reminder_create', args: { title: '复诊', due: '2026-10-20' }, preview: 'P3', hours: -1 });
    db.prepare("UPDATE pending_action SET status = 'approved' WHERE id = 'pa_2'").run();
    const report = scanDupes(db);
    expect(report.pendingCount).toBe(1);
    expect(report.groups).toHaveLength(0);
    db.close();
  });

  it('findDupes 组内按创建时间从早到晚（第一条是最初那条）', () => {
    const rows = [
      { id: 'late', householdId: 'hh', memberId: 'm1', tool: 'memory_save', args: { content: '同一件事' }, preview: 'p', createdAt: '2026-10-10T02:00:00.000Z', expiresAt: '2099-01-01T00:00:00.000Z', dedupeKey: null },
      { id: 'early', householdId: 'hh', memberId: 'm1', tool: 'memory_save', args: { content: '同一件事' }, preview: 'p', createdAt: '2026-10-10T01:00:00.000Z', expiresAt: '2099-01-01T00:00:00.000Z', dedupeKey: null },
    ];
    const groups = findDupes(rows, zoneOf, NAMES);
    expect(groups[0]?.items.map((i) => i.id)).toEqual(['early', 'late']);
  });

  it('只读连接真的写不动，也不会把老库升级', () => {
    const path = tmpFile('ro.db');
    const rw = legacyDb(path);
    legacyPending(rw, { id: 'pa_1', tool: 'reminder_create', args: { title: '交房租', due: '2026-11-01' }, preview: 'P1' });
    const tablesBefore = rw.prepare<[], { name: string }>("SELECT name FROM sqlite_master WHERE type = 'table'").all().map((t) => t.name);
    rw.close();

    const ro = openReadonlyDatabase(path);
    expect(() => ro.prepare("UPDATE pending_action SET preview = '改了' WHERE id = 'pa_1'").run()).toThrow();
    expect(() => ro.prepare('CREATE TABLE hack (id TEXT)').run()).toThrow();
    const tablesAfter = ro.prepare<[], { name: string }>("SELECT name FROM sqlite_master WHERE type = 'table'").all().map((t) => t.name);
    // 迁移没被顺手跑掉：既没多出 schema_migration，也没多出 dedupe_key 之外的任何表
    expect(tablesAfter.sort()).toEqual(tablesBefore.sort());
    expect(ro.prepare<[], { c: number}>('SELECT COUNT(*) AS c FROM pending_action').get()?.c).toBe(1);
    ro.close();
  });

  it('readPendingRows 只取需要的列，参数不是合法 JSON 时不炸', () => {
    const db = legacyDb(tmpFile('bad.db'));
    legacyPending(db, { id: 'pa_1', tool: 'reminder_create', args: { title: '买菜', due: '2026-10-18' }, preview: 'P1' });
    db.prepare(
      `INSERT INTO pending_action (id, household_id, member_id, engine_id, tool, args_json, preview, reason, status, result_json, created_at, expires_at, decided_at)
       VALUES ('pa_broken', 'hh', 'm1', NULL, 'reminder_create', '{不是JSON', '坏行', 'r', 'pending', NULL, ?, ?, NULL)`,
    ).run(new Date().toISOString(), new Date(Date.now() + 3600_000).toISOString());
    const rows = readPendingRows(db);
    expect(rows).toHaveLength(2);
    const broken = rows.find((r) => r.id === 'pa_broken');
    if (!broken) throw new Error('测试前提不成立：坏行没读出来');
    expect(broken.args).toEqual({});
    const report = scanDupes(db);
    expect(report.skipped).toBe(1);
    expect(report.groups).toHaveLength(0);
    db.close();
  });

  it('清单文案里写清只读、库路径、以及下一步用哪两条命令决定', () => {
    const db = legacyDb(tmpFile('text.db'));
    legacyPending(db, { id: 'pa_1', tool: 'reminder_create', args: { title: '续医保', due: '2026-10-30' }, preview: '创建提醒：续医保' });
    legacyPending(db, { id: 'pa_2', tool: 'reminder_create', args: { title: '续医保', due: '2026-10-30' }, preview: '创建提醒：续医保' });
    const text = renderDupes(scanDupes(db), '/data/hearth.db');
    expect(text).toContain('/data/hearth.db');
    expect(text).toContain('v21 尚未生效');
    expect(text).toContain('pa_1');
    expect(text).toContain('pa_2');
    expect(text).toContain('本命令只读，没有改动任何数据');
    expect(text).toContain('hearthd confirm reject');
    db.close();
  });
});
