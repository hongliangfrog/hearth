/**
 * E4-01：v27（候选池 suggestion + suggestion_weight）迁移的两条升级用例——任务书固定要求「空库」和「有数据」。
 * R09 只落了建表 SQL，没有测试；本轮补上，并验证"同一指纹不重复入池"这条库层保证（E3 出口的重复事务兜底）。
 */
import { describe, expect, it } from 'vitest';
import { ALL_MIGRATIONS, migrate, openDatabase, openSqlite } from '@hearth/store';
import type { Db } from '@hearth/store';

const SUGGESTION_COLUMNS = [
  'id',
  'household_id',
  'member_id',
  'origin',
  'origin_id',
  'category',
  'fingerprint',
  'title',
  'payload_json',
  'loss',
  'due_at',
  'confidence',
  'interrupt',
  'must_push',
  'score',
  'channel',
  'status',
  'feedback',
  'created_at',
  'shown_at',
  'acted_at',
];

const columns = (db: Db, table: string): string[] =>
  db.prepare<[], { name: string }>(`PRAGMA table_info(${table})`).all().map((c) => c.name);

/** suggestion 外键指向 household / member，先铺主人，否则FK 会把所有断言都"测成通过"。 */
const seedOwners = (db: Db) => {
  db.prepare(`INSERT INTO household (id, name, timezone, created_at) VALUES ('hh-1', 'h', 'Asia/Shanghai', '2026-01-01T00:00:00Z')`).run();
  db.prepare(`INSERT INTO member (id, household_id, name, role, created_at) VALUES ('mm-1', 'hh-1', 'o', 'admin', '2026-01-01T00:00:00Z')`).run();
};

const insertSuggestion = (db: Db, id: string, fingerprint: string, status = 'pending') =>
  db
    .prepare(
      `INSERT INTO suggestion (id, household_id, member_id, origin, category, fingerprint, title, status, created_at)
       VALUES (?, 'hh-1', 'mm-1', 'insight', 'general', ?, ?, ?, '2026-10-11T00:00:00Z')`,
    )
    .run(id, fingerprint, `建议 ${id}`, status);

describe('v27 suggestion 迁移', () => {
  it('空库：两张表建齐、默认值和 CHECK 在位，schema_migration 登记 (27, suggestion)', () => {
    const db = openDatabase(':memory:');
    seedOwners(db);
    for (const c of SUGGESTION_COLUMNS) expect(columns(db, 'suggestion')).toContain(c);
    expect(columns(db, 'suggestion_weight')).toEqual([
      'household_id',
      'member_id',
      'origin',
      'category',
      'weight',
      'updated_at',
    ]);
    expect(
      db.prepare<[], { name: string }>('SELECT name FROM schema_migration WHERE version = 27').get()?.name,
    ).toBe('suggestion');

    // 默认值：loss 2 / confidence 0.7 / interrupt 2 / must_push 0 / score 0 / channel hold / status pending
    insertSuggestion(db, 'sg-default', 'fp-default');
    const row = db
      .prepare<unknown[], { loss: number; confidence: number; interrupt: number; must_push: number; channel: string; status: string }>(
        'SELECT loss, confidence, interrupt, must_push, channel, status FROM suggestion WHERE id = ?',
      )
      .get('sg-default');
    expect(row).toEqual({ loss: 2, confidence: 0.7, interrupt: 2, must_push: 0, channel: 'hold', status: 'pending' });
  });

  it('CHECK 与唯一索引：渠道和状态只能取枚举值；未处理项同指纹不能重复入池，处理完才允许再提', () => {
    const db = openDatabase(':memory:');
    seedOwners(db);
    insertSuggestion(db, 'sg-1', 'fp-dup');
    // 反例：同 (household, member, fingerprint) 的第二条 pending 必须被库挡下
    expect(() => insertSuggestion(db, 'sg-2', 'fp-dup')).toThrow();
    // 反例：非法渠道 / 非法状态
    expect(() =>
      db.prepare("UPDATE suggestion SET channel = 'sms' WHERE id = 'sg-1'").run(),
    ).toThrow();
    expect(() => db.prepare("UPDATE suggestion SET status = 'cancelled' WHERE id = 'sg-1'").run()).toThrow();
    // 处理掉之后同一个指纹可以再入池（上次的建议被采纳，下次还会再来）
    db.prepare("UPDATE suggestion SET status = 'dismissed' WHERE id = 'sg-1'").run();
    insertSuggestion(db, 'sg-3', 'fp-dup');
    expect(db.prepare<[], { c: number }>('SELECT COUNT(*) AS c FROM suggestion').get()?.c).toBe(2);
  });

  it('有数据：v26 库带旧行，migrate() 升到 v27 后旧数据原样保留', () => {
    const db = openSqlite(':memory:');
    db.exec(`CREATE TABLE IF NOT EXISTS schema_migration (
      version INTEGER PRIMARY KEY,
      name TEXT NOT NULL,
      applied_at TEXT NOT NULL
    )`);
    for (const m of ALL_MIGRATIONS.filter((x) => x.version < 27)) {
      db.transaction(() => {
        db.exec(m.sql);
        db.prepare('INSERT INTO schema_migration (version, name, applied_at) VALUES (?, ?, ?)').run(
          m.version,
          m.name,
          new Date().toISOString(),
        );
      })();
    }
    db.prepare(`INSERT INTO household (id, name, timezone, created_at) VALUES ('hh-1', 'h', 'Asia/Shanghai', '2026-01-01T00:00:00Z')`).run();
    db.prepare(`INSERT INTO member (id, household_id, name, role, created_at) VALUES ('mm-1', 'hh-1', 'o', 'admin', '2026-01-01T00:00:00Z')`).run();
    db.prepare(
      `INSERT INTO life_event (id, household_id, member_id, source, source_id, fingerprint, tier, title, body, fields_json, extractor, status, merged_into, occurred_at, created_at, expires_at)
       VALUES ('le-1', 'hh-1', 'mm-1', 'sms', 'sid-1', 'fp-le', 'P2', '电费', '已缴 128.50', '{}', 'rule', 'new', NULL, '2026-10-09T00:00:00Z', '2026-10-09T00:00:00Z', '2026-10-16T00:00:00Z')`,
    ).run();

    migrate(db); // 真实入口：只补跑未应用的 v27 及之后

    for (const c of SUGGESTION_COLUMNS) expect(columns(db, 'suggestion')).toContain(c);
    const kept = db
      .prepare<unknown[], { id: string; title: string; body: string }>('SELECT id, title, body FROM life_event WHERE id = ?')
      .get('le-1');
    expect(kept).toEqual({ id: 'le-1', title: '电费', body: '已缴 128.50' });
    expect(db.prepare<[], { c: number }>('SELECT COUNT(*) AS c FROM suggestion').get()?.c).toBe(0);
  });

  it('幂等：再跑一次 migrate() 不重复应用、不报错', () => {
    const db = openDatabase(':memory:');
    const before = db.prepare<[], { n: number }>('SELECT COUNT(*) AS n FROM schema_migration').get()?.n;
    migrate(db);
    expect(db.prepare<[], { n: number }>('SELECT COUNT(*) AS n FROM schema_migration').get()?.n).toBe(before);
  });
});
