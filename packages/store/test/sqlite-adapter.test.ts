/**
 * SQLite 后端适配层（docs/R05_PLAN.md W12.1，任务 0.2）。
 *
 * 两类测试，分工不同：
 * 1) 纯函数：参数归一与 FTS 摘除，不碰后端，永远跑。
 * 2) 对拍：同一批 SQL 在 better-sqlite3 与 node:sqlite 上各跑一遍，结果必须一字不差。
 *    这台机器没有可用的 node:sqlite（Node 太旧或没开 --experimental-sqlite）时整组 skip——
 *    跳过要在报告里看得见，不许假装通过。
 */
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import Database from 'better-sqlite3';
import {
  ALL_MIGRATIONS,
  ftsAvailable,
  namedPrefixOf,
  normalizeArgs,
  openDatabase,
  openNodeDb,
  openSqlite,
  sqliteBackend,
  withoutFts,
} from '@hearth/store';
import type { Db } from '@hearth/store';
import { MIGRATIONS } from '../src/migrations.js';

// ============================================================================
// 纯函数
// ============================================================================

describe('后端选择', () => {
  it('只有 HEARTH_SQLITE=node 才换后端，其它一律 better-sqlite3', () => {
    expect(sqliteBackend({})).toBe('better-sqlite3');
    expect(sqliteBackend({ HEARTH_SQLITE: 'node' })).toBe('node');
    expect(sqliteBackend({ HEARTH_SQLITE: ' NODE ' })).toBe('node');
    expect(sqliteBackend({ HEARTH_SQLITE: 'better-sqlite3' })).toBe('better-sqlite3');
    // 写错值不猜：留在默认后端，行为与升级前一致
    expect(sqliteBackend({ HEARTH_SQLITE: 'sqlite' })).toBe('better-sqlite3');
  });
});

describe('命名参数前缀识别与归一', () => {
  it('认出 SQL 里用的前缀字符', () => {
    expect(namedPrefixOf('SELECT * FROM t WHERE a = @a AND b = @b')).toBe('@');
    expect(namedPrefixOf('SELECT * FROM t WHERE a = :a')).toBe(':');
    expect(namedPrefixOf('SELECT 1')).toBeNull();
    // 混用两种前缀：不猜，返回 null（本项目不会走到）
    expect(namedPrefixOf('SELECT * FROM t WHERE a = @a AND b = :b')).toBeNull();
  });

  it('裸键补上 SQL 里的那个前缀，已带前缀的不动', () => {
    const sql = 'SELECT * FROM t WHERE household_id = @h AND n = @n';
    expect(normalizeArgs(sql, [{ h: 'H', n: 3 }])).toEqual([{ '@h': 'H', '@n': 3 }]);
    expect(normalizeArgs(sql, [{ '@h': 'H', n: 3 }])).toEqual([{ '@h': 'H', '@n': 3 }]);
  });

  it('undefined 一律变 null（与 better-sqlite3 一致）', () => {
    expect(normalizeArgs('UPDATE t SET v = ?', [undefined])).toEqual([null]);
    expect(normalizeArgs('UPDATE t SET a = ?, b = ?', [undefined, 'x'])).toEqual([null, 'x']);
  });

  it('boolean 变 1/0（better-sqlite3 这里是抛错的，见 bindValue 注释）', () => {
    expect(normalizeArgs('UPDATE t SET v = ?', [true])).toEqual([1]);
    expect(normalizeArgs('UPDATE t SET v = ?', [false])).toEqual([0]);
  });

  it('位置参数不受前缀逻辑影响；Buffer 当值原样传', () => {
    const buf = Buffer.from('hi');
    expect(normalizeArgs('UPDATE t SET v = ?', ['x'])).toEqual(['x']);
    expect(normalizeArgs('INSERT INTO t(v) VALUES (?)', [buf])).toEqual([buf]);
    expect(normalizeArgs('SELECT 1', [])).toEqual([]);
  });

  it('SQL 没有命名参数时，对象参数不会被误改', () => {
    const obj = { a: 1 };
    expect(normalizeArgs('INSERT INTO t(v) VALUES (?)', [obj])).toEqual([obj]);
  });
});

describe('withoutFts：只摘 FTS，别的一根手指都不动', () => {
  const v1 = MIGRATIONS.find((m) => m.version === 1);
  if (!v1) throw new Error('迁移 v1 不见了，这个测试的前提不成立');

  it('摘掉后没有 fts5 / memory_fts，但业务表与索引都在', () => {
    const stripped = withoutFts(v1.sql);
    expect(stripped).not.toMatch(/fts5/i);
    expect(stripped).not.toMatch(/memory_fts/i);
    expect(stripped).toMatch(/CREATE TABLE household\b/);
    expect(stripped).toMatch(/CREATE TABLE memory\b/);
    expect(stripped).toMatch(/CREATE INDEX memory_owner/);
    expect(stripped).toMatch(/CREATE TABLE reminder\b/);
  });

  it('摘完的脚本在真 SQLite 上能跑通（这才是"降级不卡死迁移"的证据）', () => {
    const db = new Database(':memory:');
    try {
      db.exec(withoutFts(v1.sql));
      db.prepare('INSERT INTO household (id, name, timezone, created_at) VALUES (?,?,?,?)').run(
        'h1',
        '家',
        'Asia/Shanghai',
        '2026-10-08T00:00:00.000Z',
      );
      db.prepare(
        'INSERT INTO member (id, household_id, name, role, created_at) VALUES (?,?,?,?,?)',
      ).run('e1', 'h1', '我', 'adult', '2026-10-08T00:00:00.000Z');
      db.prepare(
        'INSERT INTO memory (id, household_id, owner_member_id, content, created_at, updated_at) VALUES (?,?,?,?,?,?)',
      ).run('m1', 'h1', 'e1', '内容', '2026-10-08T00:00:00.000Z', '2026-10-08T00:00:00.000Z');
      expect(db.prepare('SELECT COUNT(*) AS n FROM memory').get()).toEqual({ n: 1 });
      expect(db.prepare('SELECT COUNT(*) AS n FROM sqlite_master').get()).toBeTruthy();
    } finally {
      db.close();
    }
  });

  it('不含 FTS 的触发器不会被误删', () => {
    const sql = `CREATE TABLE a(x);
CREATE TRIGGER a_touch AFTER INSERT ON a BEGIN UPDATE a SET x = x + 1; END;
`;
    expect(withoutFts(sql)).toContain('CREATE TRIGGER a_touch');
  });
});

describe('ftsAvailable', () => {
  it('better-sqlite3 上应为 true（本项目依赖 trigram 分词）', () => {
    const db = new Database(':memory:');
    try {
      expect(ftsAvailable(db)).toBe(true);
    } finally {
      db.close();
    }
  });

  it('探测用的临时表不会留下残渣', () => {
    const db = new Database(':memory:');
    try {
      ftsAvailable(db);
      const left = db
        .prepare<
          [],
          { name: string }
        >("SELECT name FROM sqlite_temp_master WHERE name LIKE '_hearth_%'")
        .all();
      expect(left).toEqual([]);
    } finally {
      db.close();
    }
  });
});

// ============================================================================
// 后端对拍
// ============================================================================

function nodeBackendUsable(): boolean {
  try {
    openNodeDb(':memory:').close();
    return true;
  } catch {
    return false;
  }
}

const HAS_NODE = nodeBackendUsable();

describe.skipIf(!HAS_NODE)('node:sqlite 与 better-sqlite3 同结果', () => {
  const STMTS = [
    `CREATE TABLE t (id TEXT PRIMARY KEY, n INTEGER, flag INTEGER, note TEXT)`,
    `INSERT INTO t (id, n, flag, note) VALUES ('a', 1, 0, 'first')`,
    `INSERT INTO t (id, n, flag, note) VALUES ('b', 2, 1, NULL)`,
    `INSERT INTO t (id, n, flag, note) VALUES ('c', 3, 0, 'third')`,
  ];

  /** 两边各建一次表，跑同一段 body，比对返回值。 */
  function pair<T>(body: (db: Db) => T): { ref: T; node: T } {
    const ref = new Database(':memory:') as unknown as Db;
    const node = openNodeDb(':memory:') as unknown as Db;
    try {
      for (const d of [ref, node]) for (const s of STMTS) d.exec(s);
      return { ref: body(ref), node: body(node) };
    } finally {
      ref.close();
      node.close();
    }
  }

  it('node 后端走的是同一个出口函数 openSqlite()', () => {
    const prev = process.env.HEARTH_SQLITE;
    process.env.HEARTH_SQLITE = 'node';
    try {
      const db = openSqlite(':memory:');
      expect(db.prepare('SELECT 1 AS one').get()).toEqual({ one: 1 });
      db.close();
    } finally {
      if (prev === undefined) delete process.env.HEARTH_SQLITE;
      else process.env.HEARTH_SQLITE = prev;
    }
  });

  it('all() / get() 的行一致，缺行都是 undefined', () => {
    const r = pair((db) => ({
      all: db.prepare<[], { id: string; n: number }>('SELECT id, n FROM t ORDER BY id').all(),
      one: db
        .prepare<[string], { id: string; n: number }>('SELECT id, n FROM t WHERE id = ?')
        .get('b'),
      missing: db.prepare<[string], { id: string }>('SELECT id FROM t WHERE id = ?').get('zz'),
    }));
    expect(r.node).toEqual(r.ref);
    // 真的确认一下形状，而不是两边都空
    expect(r.ref.all).toHaveLength(3);
    expect(r.ref.missing).toBeUndefined();
  });

  it('命名参数（@ + 裸键对象）两边同结果', () => {
    const r = pair((db) => ({
      named: db
        .prepare<
          { limit: number; flag: number },
          { id: string }
        >('SELECT id FROM t WHERE n < @limit AND flag = @flag ORDER BY id')
        .all({ limit: 3, flag: 0 }),
      like: db
        .prepare<{ q: string }, { id: string }>("SELECT id FROM t WHERE note LIKE @q ESCAPE '\\'")
        .all({ q: '%fir%' }),
    }));
    expect(r.node).toEqual(r.ref);
    expect(r.ref.named).toEqual([{ id: 'a' }]);
    expect(r.ref.like).toEqual([{ id: 'a' }]);
  });

  it('undefined 绑定落成 NULL，与参照一致', () => {
    const r = pair((db) => {
      db.prepare('UPDATE t SET note = ? WHERE id = ?').run(undefined, 'a');
      return db
        .prepare<[string], { note: string | null }>('SELECT note FROM t WHERE id = ?')
        .get('a');
    });
    expect(r.node).toEqual(r.ref);
    expect(r.ref).toEqual({ note: null });
  });

  it('boolean 绑定：node 后端写成 1/0 而不是崩（better-sqlite3 在此抛错，故不比对）', () => {
    const db = openNodeDb(':memory:');
    try {
      for (const s of STMTS) db.exec(s);
      db.prepare('UPDATE t SET flag = ?, note = ? WHERE id = ?').run(true, 'x', 'c');
      // NodeDb 自己的接口：一个类型参数是行类型
      expect(
        db
          .prepare<{ flag: number; note: string }>('SELECT flag, note FROM t WHERE id = ?')
          .get('c'),
      ).toEqual({
        flag: 1,
        note: 'x',
      });
    } finally {
      db.close();
    }
  });

  it('run().changes 同数（全库靠它判断有没有改到行）', () => {
    const r = pair((db) => ({
      updated: Number(db.prepare('UPDATE t SET n = n + 10 WHERE flag = ?').run(0).changes),
      nothing: Number(db.prepare('UPDATE t SET n = n + 10 WHERE id = ?').run('zz').changes),
    }));
    expect(r.node).toEqual(r.ref);
    expect(r.ref).toEqual({ updated: 2, nothing: 0 });
  });

  it('pragma()：写式返空行集，读式默认返整行，只有 simple 才取标量', () => {
    // 这三种形状在 better-sqlite3 上是实测出来的（不是猜的），手机后端必须一模一样；
    // 写式返 []、读式返 [{user_version:7}]、simple 返 7。
    const r = pair((db) => ({
      write: db.pragma('user_version = 7'),
      rows: db.pragma('user_version'),
      simple: db.pragma('user_version', { simple: true }),
    }));
    expect(r.node).toEqual(r.ref);
    expect(r.ref).toEqual({ write: [], rows: [{ user_version: 7 }], simple: 7 });
  });

  it('exec() 一次跑多条语句', () => {
    const r = pair((db) => {
      db.exec("UPDATE t SET n = 100 WHERE id = 'a'; DELETE FROM t WHERE id = 'b';");
      return db.prepare<[], { id: string; n: number }>('SELECT id, n FROM t ORDER BY id').all();
    });
    expect(r.node).toEqual(r.ref);
    expect(r.ref).toEqual([
      { id: 'a', n: 100 },
      { id: 'c', n: 3 },
    ]);
  });

  it('事务：提交与回滚两边一致，回滚后 inTransaction 归位', () => {
    const r = pair((db) => {
      const insert = db.prepare('INSERT INTO t (id, n, flag, note) VALUES (?, ?, ?, ?)');
      const commit = db.transaction(() => {
        insert.run('d', 4, 0, 'four');
      });
      commit();
      let rolledBack = false;
      try {
        db.transaction(() => {
          insert.run('e', 5, 0, 'five');
          throw new Error('故意失败');
        })();
      } catch {
        rolledBack = true;
      }
      return {
        rows: db.prepare<[], { id: string }>('SELECT id FROM t ORDER BY id').all(),
        rolledBack,
        stillOpen: db.inTransaction,
      };
    });
    expect(r.node).toEqual(r.ref);
    // 种子数据是 a/b/c 三行：提交一个 d、回滚一个 e，剩下的就是 a/b/c/d
    expect(r.ref.rows).toEqual([{ id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'd' }]);
    expect(r.ref.rolledBack).toBe(true);
    expect(r.ref.stillOpen).toBe(false);
  });

  it('嵌套事务用 SAVEPOINT：内层失败只回滚内层', () => {
    const r = pair((db) => {
      const insert = db.prepare('INSERT INTO t (id, n, flag, note) VALUES (?, ?, ?, ?)');
      db.transaction(() => {
        insert.run('x', 1, 0, 'outer');
        try {
          db.transaction(() => {
            insert.run('y', 2, 0, 'inner');
            throw new Error('内层故意失败');
          })();
        } catch {
          /* 内层已回滚，外层继续 */
        }
        insert.run('z', 3, 0, 'after');
      })();
      return db.prepare<[], { id: string }>('SELECT id FROM t ORDER BY id').all();
    });
    expect(r.node).toEqual(r.ref);
    expect(r.ref).toEqual([{ id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'x' }, { id: 'z' }]);
  });

  it('事务函数上的 deferred / immediate / exclusive（与 better-sqlite3 同一套调用形状）', () => {
    const r = pair((db) => {
      const insert = db.prepare('INSERT INTO t (id, n, flag, note) VALUES (?, ?, ?, ?)');
      // better-sqlite3 是把这三个属性挂在 db.transaction(fn) 返回的那个函数上，不挂在 transaction 本身
      db.transaction(() => {
        insert.run('i', 9, 0, 'imm');
      }).immediate();
      db.transaction(() => {
        insert.run('q', 8, 0, 'exc');
      }).exclusive();
      return db
        .prepare<
          [string, string],
          { id: string }
        >('SELECT id FROM t WHERE id IN (?, ?) ORDER BY id')
        .all('i', 'q');
    });
    expect(r.node).toEqual(r.ref);
    expect(r.ref).toEqual([{ id: 'i' }, { id: 'q' }]);
  });

  it('backup() 出来的文件是一份能打开、数据齐全的库', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'hearth-sqlite-adapter-'));
    const file = join(dir, 'snap.db');
    try {
      const node = openNodeDb(':memory:');
      node.exec('CREATE TABLE t(x)');
      node.prepare('INSERT INTO t VALUES (?)').run(42);
      await node.backup(file);
      node.close();
      const opened = new Database(file, { readonly: true });
      expect(opened.prepare('SELECT x FROM t').all()).toEqual([{ x: 42 }]);
      opened.close();
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it('整套迁移在 node 后端能跑完（Phone_Core 能不能起身的门槛）', () => {
    const prev = process.env.HEARTH_SQLITE;
    process.env.HEARTH_SQLITE = 'node';
    try {
      const db = openDatabase(':memory:');
      try {
        const applied = db
          .prepare<[], { version: number }>('SELECT version FROM schema_migration ORDER BY version')
          .all();
        expect(applied).toHaveLength(ALL_MIGRATIONS.length);
        expect(applied.at(-1)?.version).toBe(ALL_MIGRATIONS.at(-1)?.version);
        const tables = new Set(
          db
            .prepare<[], { name: string }>("SELECT name FROM sqlite_master WHERE type = 'table'")
            .all()
            .map((r) => r.name),
        );
        for (const t of ['household', 'member', 'memory', 'reminder'])
          expect(tables.has(t)).toBe(true);
        // FTS 要么本来就有，要么被摘干净——不能留半截（半截就是迁移卡死）
        const hasFts = tables.has('memory_fts');
        expect(hasFts).toBe(ftsAvailable(db));
      } finally {
        db.close();
      }
    } finally {
      if (prev === undefined) delete process.env.HEARTH_SQLITE;
      else process.env.HEARTH_SQLITE = prev;
    }
  });
});
