/**
 * E3-04：v25（facts）迁移的两条升级用例。
 * 注：设计 §2.2 写"六张事实表"，实现按代码事实是单宽表 fact + fact_source（R10 偏差 1）。
 */
import { describe, expect, it } from 'vitest';
import { ALL_MIGRATIONS, migrate, openDatabase, openSqlite } from '@hearth/store';
import type { Db } from '@hearth/store';

const columns = (db: Db, table: string): string[] =>
  db.prepare<[], { name: string }>(`PRAGMA table_info(${table})`).all().map((c) => c.name);

describe('v25 facts 迁移', () => {
  it('空库：fact / fact_source 建齐，matter 挂上 fact_kind 与 fact_id，登记 (25, facts)', () => {
    const db = openDatabase(':memory:');
    for (const c of ['kind', 'dedupe_key', 'due_at', 'amount_cents', 'verified_at', 'attrs_json']) expect(columns(db, 'fact')).toContain(c);
    for (const c of ['fact_id', 'life_event_id', 'label']) expect(columns(db, 'fact_source')).toContain(c);
    const mc = columns(db, 'matter');
    expect(mc).toContain('fact_kind');
    expect(mc).toContain('fact_id');
    expect(db.prepare<[], { name: string }>("SELECT name FROM schema_migration WHERE version = 25").get()?.name).toBe('facts');
  });

  it('有数据：v24 库带 life_event 旧行，migrate() 补出事实表且旧行保留', () => {
    const db = openSqlite(':memory:');
    db.exec(`CREATE TABLE IF NOT EXISTS schema_migration (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)`);
    for (const m of ALL_MIGRATIONS.filter((x) => x.version < 25)) {
      db.transaction(() => {
        db.exec(m.sql);
        db.prepare('INSERT INTO schema_migration (version, name, applied_at) VALUES (?, ?, ?)').run(m.version, m.name, new Date().toISOString());
      })();
    }
    db.prepare(`INSERT INTO household (id, name, timezone, created_at) VALUES ('hh-1', 'h', 'Asia/Shanghai', '2026-01-01T00:00:00Z')`).run();
    db.prepare(`INSERT INTO member (id, household_id, name, role, created_at) VALUES ('mm-1', 'hh-1', 'o', 'admin', '2026-01-01T00:00:00Z')`).run();
    db.prepare(
      `INSERT INTO life_event (id, household_id, member_id, source, source_id, fingerprint, tier, body, created_at, occurred_at, expires_at)
       VALUES ('lev-1', 'hh-1', 'mm-1', 'sms', 's1', 'fp1', 'P2', '旧事件', '2026-10-10T00:00:00Z', '2026-10-10T00:00:00Z', '2026-11-10T00:00:00Z')`,
    ).run();

    migrate(db);

    expect(columns(db, 'fact')).toContain('dedupe_key');
    expect(columns(db, 'matter')).toContain('fact_id');
    const kept = db.prepare<unknown[], { body: string }>('SELECT body FROM life_event WHERE id = ?').get('lev-1');
    expect(kept?.body).toBe('旧事件');
  });
});
