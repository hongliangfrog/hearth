import { mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import type { Database as DatabaseType } from 'better-sqlite3';
import { HearthError } from '@hearth/core';
import { MIGRATIONS as BASE_MIGRATIONS } from './migrations.js';
import { EXT_MIGRATIONS } from './migrations-ext.js';
import { ftsAvailable, openSqlite, sqliteBackend, withoutFts } from './sqlite.js';

export type Db = DatabaseType;

/** 全部迁移：v1–v15 在 migrations.ts，v16 起在 migrations-ext.ts。对外暴露是为了让测试能拿“真的会被跑的那份清单”对数。*/
export const ALL_MIGRATIONS = [...BASE_MIGRATIONS, ...EXT_MIGRATIONS];
const MIGRATIONS = ALL_MIGRATIONS;

/** 打开数据库并执行未应用的迁移。 */
export function openDatabase(path: string): Db {
  mkdirSync(dirname(path), { recursive: true });
  // 后端由 HEARTH_SQLITE 选（docs/R05_PLAN.md W12.1）：没设就是 better-sqlite3，行为与之前一致
  const db = openSqlite(path);
  db.pragma('journal_mode = WAL');
  db.pragma('foreign_keys = ON');
  db.pragma('busy_timeout = 5000');
  db.pragma('synchronous = NORMAL');
  migrate(db);
  return db;
}

/**
 * 只读打开：不跑迁移、不写一个字节，也不会跟正在运行的服务抢写锁。
 *
 * 为什么需要它：存量排查（R06 M0 的重复待确认清单）要在「v21 还没生效、
 * dedupe_key 这一列还不存在」的线上库上跑，走 openDatabase 就等于替主人把库升级了。
 * 调用方只许 SELECT，并且**必须写清列名**（`SELECT *` 会带上不存在或新增的列）。
 */
export function openReadonlyDatabase(path: string): Db {
  const db = openSqlite(path, { readonly: true });
  db.pragma('busy_timeout = 5000');
  return db;
}

export function migrate(db: Db): void {
  db.exec(`CREATE TABLE IF NOT EXISTS schema_migration (
    version INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    applied_at TEXT NOT NULL
  )`);
  const applied = new Set(
    db
      .prepare<[], { version: number }>('SELECT version FROM schema_migration')
      .all()
      .map((r) => r.version),
  );
  const latestKnown = MIGRATIONS.at(-1)?.version ?? 0;
  const maxApplied = Math.max(0, ...applied);
  if (maxApplied > latestKnown) {
    throw new HearthError(
      'db_too_new',
      `数据库版本（${maxApplied}）高于当前程序支持的版本（${latestKnown}），请升级 Hearth`,
    );
  }

  // node 后端 + 内置 SQLite 没编 FTS5/trigram：v1 里那段全文索引建不起来会让整个迁移卡死。
  // 只在这种情形下摘掉 FTS 段（表、列、索引一个不动）；better-sqlite3 默认路径永不进来。
  // 记忆检索本来就走 LIKE（全库没有一处读 memory_fts），所以降级不改变行为，只是没有全文索引。
  const skipFts = sqliteBackend() === 'node' && !ftsAvailable(db);

  for (const m of MIGRATIONS) {
    if (applied.has(m.version)) continue;
    const sql = skipFts && /fts5/i.test(m.sql) ? withoutFts(m.sql) : m.sql;
    db.transaction(() => {
      db.exec(sql);
      db.prepare('INSERT INTO schema_migration (version, name, applied_at) VALUES (?, ?, ?)').run(
        m.version,
        m.name,
        new Date().toISOString(),
      );
    })();
  }
}
