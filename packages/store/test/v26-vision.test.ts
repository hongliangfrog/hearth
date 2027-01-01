/**
 * E2b-04：v26（vision）迁移的两条升级用例——任务书固定要求「空库」和「有数据」各一条。
 * - 空库：openDatabase 全量迁移后，media_item 带六个新列，schema_migration 登记 (26,'vision')。
 * - 有数据：手工把库推到 v25（跑 version<26 的全部迁移并登记），插入一行旧结构数据，
 *   再调真实 migrate()——只补跑 v26 起，旧行必须原样保留、新列为 NULL。
 */
import { describe, expect, it } from 'vitest';
import { ALL_MIGRATIONS, migrate, openDatabase, openSqlite } from '@hearth/store';
import type { Db } from '@hearth/store';

const NEW_COLUMNS = ['image_type', 'extract_json', 'summary', 'phash', 'life_event_id', 'local_uri_hint'];

const columns = (db: Db, table: string): string[] =>
  db.prepare<[], { name: string }>(`PRAGMA table_info(${table})`).all().map((c) => c.name);

describe('v26 vision 迁移', () => {
  it('空库：openDatabase 后 media_item 有六个新列，且 schema_migration 登记 (26, vision)', () => {
    const db = openDatabase(':memory:');
    const cols = columns(db, 'media_item');
    for (const c of NEW_COLUMNS) expect(cols).toContain(c);
    const row = db
      .prepare<[], { name: string }>("SELECT name FROM schema_migration WHERE version = 26")
      .get();
    expect(row?.name).toBe('vision');
  });

  it('有数据：v25 库带旧行，migrate() 升到 v26 后行保留、新列 NULL', () => {
    const db = openSqlite(':memory:');
    db.exec(`CREATE TABLE IF NOT EXISTS schema_migration (
      version INTEGER PRIMARY KEY,
      name TEXT NOT NULL,
      applied_at TEXT NOT NULL
    )`);
    // 模拟"程序曾经跑到 v25"：逐条执行并登记所有 version < 26 的迁移
    for (const m of ALL_MIGRATIONS.filter((x) => x.version < 26)) {
      db.transaction(() => {
        db.exec(m.sql);
        db.prepare('INSERT INTO schema_migration (version, name, applied_at) VALUES (?, ?, ?)').run(
          m.version,
          m.name,
          new Date().toISOString(),
        );
      })();
    }
    // 旧结构的一行数据（不带任何新列）；外键链按 schema 补齐
    db.prepare(`INSERT INTO household (id, name, timezone, created_at) VALUES ('hh-1', 'h', 'Asia/Shanghai', '2026-01-01T00:00:00Z')`).run();
    db.prepare(`INSERT INTO member (id, household_id, name, role, created_at) VALUES ('mm-1', 'hh-1', 'o', 'admin', '2026-01-01T00:00:00Z')`).run();
    db.prepare(
      `INSERT INTO media_batch (id, household_id, member_id, source, note, count, status, created_at, updated_at)
       VALUES ('mb-1', 'hh-1', 'mm-1', 'phone', NULL, 1, 'done', '2026-10-01T00:00:00Z', '2026-10-01T00:00:00Z')`,
    ).run();
    db.prepare(
      `INSERT INTO media_item (id, batch_id, household_id, idx, sha256, mime, ocr_text, kind, status, created_at)
       VALUES ('mi-1', 'mb-1', 'hh-1', 0, 'abc123', 'image/png', '电费 128.50', '账单', 'done', '2026-10-01T00:00:00Z')`,
    ).run();

    migrate(db); // 真实入口：只补跑未应用的 v26 及之后

    for (const c of NEW_COLUMNS) expect(columns(db, 'media_item')).toContain(c);
    const kept = db
      .prepare<unknown[], { sha256: string; ocr_text: string; image_type: null; summary: null }>(
        'SELECT sha256, ocr_text, image_type, summary FROM media_item WHERE id = ?',
      )
      .get('mi-1');
    expect(kept?.sha256).toBe('abc123');
    expect(kept?.ocr_text).toBe('电费 128.50');
    expect(kept?.image_type).toBeNull(); // 旧行没有被伪抽取
    expect(kept?.summary).toBeNull();
    expect(
      db.prepare<[], { c: number }>('SELECT COUNT(*) AS c FROM media_item').get()?.c,
    ).toBe(1);
  });

  it('幂等：再跑一次 migrate() 不重复应用、不报错', () => {
    const db = openDatabase(':memory:');
    const before = db
      .prepare<[], { n: number }>('SELECT COUNT(*) AS n FROM schema_migration')
      .get()?.n;
    migrate(db);
    const after = db
      .prepare<[], { n: number }>('SELECT COUNT(*) AS n FROM schema_migration')
      .get()?.n;
    expect(after).toBe(before);
  });
});
