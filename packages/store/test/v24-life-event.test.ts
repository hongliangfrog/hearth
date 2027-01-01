/**
 * E3-01：v24（life_event）迁移的两条升级用例（任务书固定要求空库 + 有数据）。
 */
import { describe, expect, it } from 'vitest';
import { ALL_MIGRATIONS, migrate, openDatabase, openSqlite } from '@hearth/store';
import type { Db } from '@hearth/store';

const columns = (db: Db, table: string): string[] =>
  db.prepare<[], { name: string }>(`PRAGMA table_info(${table})`).all().map((c) => c.name);

const requiredCols = ['source', 'source_id', 'fingerprint', 'tier', 'body', 'fields_json', 'extractor', 'status', 'merged_into', 'occurred_at', 'expires_at'];

describe('v24 life_event 迁移', () => {
  it('空库：建表带全部列、两个索引，schema_migration 登记 (24, life_event)', () => {
    const db = openDatabase(':memory:');
    for (const c of requiredCols) expect(columns(db, 'life_event')).toContain(c);
    const idx = db.prepare<[], { name: string }>("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'life_event'").all().map((r) => r.name);
    expect(idx).toContain('life_event_fp');
    expect(idx).toContain('life_event_status');
    expect(db.prepare<[], { name: string }>("SELECT name FROM schema_migration WHERE version = 24").get()?.name).toBe('life_event');
  });

  it('有数据：v23 库带旧行，migrate() 升出 life_event 表且旧数据不动', () => {
    const db = openSqlite(':memory:');
    db.exec(`CREATE TABLE IF NOT EXISTS schema_migration (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)`);
    for (const m of ALL_MIGRATIONS.filter((x) => x.version < 24)) {
      db.transaction(() => {
        db.exec(m.sql);
        db.prepare('INSERT INTO schema_migration (version, name, applied_at) VALUES (?, ?, ?)').run(m.version, m.name, new Date().toISOString());
      })();
    }
    // 升级前的既有数据（household 链）
    db.prepare(`INSERT INTO household (id, name, timezone, created_at) VALUES ('hh-1', 'h', 'Asia/Shanghai', '2026-01-01T00:00:00Z')`).run();
    db.prepare(`INSERT INTO member (id, household_id, name, role, created_at) VALUES ('mm-1', 'hh-1', 'o', 'admin', '2026-01-01T00:00:00Z')`).run();

    migrate(db);

    expect(columns(db, 'life_event').length).toBeGreaterThan(10); // 表补建出来了
    expect(db.prepare<[], { n: number }>("SELECT COUNT(*) AS n FROM member").get()?.n).toBe(1); // 旧行原样
    // 新表可用：真实仓储写读一圈
    db.prepare(
      `INSERT INTO life_event (id, household_id, member_id, source, source_id, fingerprint, tier, body, created_at, occurred_at, expires_at)
       VALUES ('lev-1', 'hh-1', 'mm-1', 'sms', 's1', 'fp1', 'P2', '交电费', '2026-10-10T00:00:00Z', '2026-10-10T00:00:00Z', '2026-11-10T00:00:00Z')`,
    ).run();
    expect(db.prepare<unknown[], { body: string }>('SELECT body FROM life_event WHERE id = ?').get('lev-1')?.body).toBe('交电费');
  });
});
