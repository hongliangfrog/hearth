import { rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { HearthError } from '@hearth/core';
import type { Db } from './db.js';

/*
 * SQLite 后端适配层（docs/R05_PLAN.md W12.1，任务 0.2）。
 *
 * 为什么要有这一层：Termux 里 `npm i better-sqlite3` 要现场编译原生模块（手机上没有可用的预编译包），
 * 装不上就整个 Phone_Core 起不来。Node 22.5+ 自带 `node:sqlite`，能力够本项目用。
 *
 * **包装层只保证本项目用到的子集**：prepare（run / get / all）、exec、pragma、
 * transaction（含嵌套，用 SAVEPOINT）、close、backup。没实现的 better-sqlite3 特性：
 * 自定义函数 / 聚合、loadExtension、safeIntegers、raw / pluck / iterate、column、serialize、keyVacuum。
 * 用到的就是这些：全库 `db.` 上只出现 prepare / transaction / pragma / exec / close / backup，
 * `iterate` 一处都没有（已 grep），所以不实现它——少一段没人验证过的代码。
 *
 * 公开类型 `Db` 不变（还是 better-sqlite3 的 Database），转换只发生在 openSqlite() 出口处的一次
 * `as unknown as Db`：全库 180+ 处 `prepare<Params, Row>` 的泛型签名因此一个都不用改。
 * 代价：包装类的运行时形状没被 TS 校验过，靠 `packages/store/test/sqlite-adapter.test.ts` 与
 * better-sqlite3 对拍兜住（同一批 SQL，两种后端比结果）。
 *
 * 后端选择：`process.env.HEARTH_SQLITE === 'node'` → node:sqlite；其它任何值（含没设）→ better-sqlite3，
 * 默认路径一行行为都不变（plan 第 519 行的要求）。
 */

export type SqliteBackend = 'better-sqlite3' | 'node';

/** 本次进程用哪个后端。只在打开库时读一次环境变量，避免中途被改。 */
export function sqliteBackend(env: NodeJS.ProcessEnv = process.env): SqliteBackend {
  return env.HEARTH_SQLITE?.trim().toLowerCase() === 'node' ? 'node' : 'better-sqlite3';
}

/** `.run()` 的结果：本项目只看 `changes`（`lastInsertRowid` 全库未用）。 */
export interface SqlRunResult {
  changes: number | bigint;
  lastInsertRowid: number | bigint;
}

export interface SqlStatement<Row = Record<string, unknown>> {
  run(...params: unknown[]): SqlRunResult;
  get(...params: unknown[]): Row | undefined;
  all(...params: unknown[]): Row[];
}

/** 适配层自己承诺实现的接口（`Db` 的子集，方法名与 better-sqlite3 一字不差）。 */
export interface SqliteDb {
  prepare<Row = Record<string, unknown>>(sql: string): SqlStatement<Row>;
  exec(sql: string): void;
  pragma(source: string, options?: { simple?: boolean }): unknown;
  transaction<T extends (...args: never[]) => unknown>(
    fn: T,
  ): T & { deferred: T; immediate: T; exclusive: T };
  backup(destination: string): Promise<unknown>;
  close(): void;
  readonly inTransaction: boolean;
}

// ===========================================================================
// 模块加载
// ===========================================================================

const requireFromHere = createRequire(import.meta.url);

/**
 * 用变量名 require：TS 不会去解析 `node:sqlite` 的类型声明。
 * 这样 `@types/node` 里有没有 sqlite 的类型、Node 版本够不够，都不影响本项目编译；
 * 拿不到就返回 undefined，由调用方给一句人话错误。
 */
function loadModule(name: string): Record<string, unknown> | undefined {
  try {
    return requireFromHere(name) as Record<string, unknown>;
  } catch {
    return undefined;
  }
}

/**
 * better-sqlite3 也必须 lazy 加载：它 index.js 一上来就 require 编译好的 .node 原生包，
 * 在手机上（没编译环境）顶层 import 它会让整个 @hearth/store 直接加载失败，
 * 连“改用 node:sqlite”这条退路都走不到。所以两个后端都只在真要用的时候才加载。
 * CJS 导出就是一个类，`esModuleInterop` 下还可能包一层 default：两种都接住。
 */
function loadConstructor(name: string): (DatabaseCtor & Record<string, unknown>) | undefined {
  let mod: unknown;
  try {
    mod = requireFromHere(name);
  } catch {
    return undefined;
  }
  if (typeof mod === 'function') return mod as DatabaseCtor & Record<string, unknown>;
  if (mod && typeof mod === 'object') {
    const rec = mod as Record<string, unknown>;
    const ctor = rec['default'] ?? rec;
    if (typeof ctor === 'function') return ctor as DatabaseCtor & Record<string, unknown>;
  }
  return undefined;
}

interface RawStatement {
  run(...args: unknown[]): { changes: number | bigint; lastInsertRowid: number | bigint };
  get(...args: unknown[]): unknown;
  all(...args: unknown[]): unknown[];
}

interface RawDb {
  prepare(sql: string): RawStatement;
  exec(sql: string): void;
  close(): void;
}

type DatabaseCtor = new (path: string, options?: unknown) => RawDb;
type BackupFn = (source: RawDb, destination: string) => Promise<unknown>;

/** node:sqlite 打不开时的人话原因。 */
const NODE_SQLITE_MISSING =
  '环境里没有可用的 node:sqlite（Node 需 ≥ 22.19；更早的版本要加 --experimental-sqlite 才有）。' +
  '要么换 Node，要么去掉 HEARTH_SQLITE=node 改装 better-sqlite3';

/** better-sqlite3 打不开时的人话原因（Termux 上最常见：原生模块没编译成功）。 */
const BETTER_SQLITE_MISSING =
  'better-sqlite3 没装好（它需要现场编译原生模块）。要么重装它，要么设 HEARTH_SQLITE=node 用 Node 自带的 SQLite';

// ===========================================================================
// 参数归一：三处后端差异
// ===========================================================================

const PREFIX_CHARS = ['@', ':', '$'];
const NAMED_PARAM = /([@$:])([A-Za-z_][A-Za-z0-9_]*)/g;

/**
 * SQL 里用到的命名参数前缀字符。本项目只用 `@`（已 grep 全库确认没有 `:` / `$` 形式）。
 * 混用多种前缀时返回 null：不动键名，让底层自己报「未知参数」，比猜一个前缀更诚实。
 */
export function namedPrefixOf(sql: string): string | null {
  const found = new Set<string>();
  NAMED_PARAM.lastIndex = 0;
  for (let m = NAMED_PARAM.exec(sql); m !== null; m = NAMED_PARAM.exec(sql)) {
    found.add(m[1]);
  }
  return found.size === 1 ? [...found][0] : null;
}

const isPlainObject = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' &&
  v !== null &&
  !Array.isArray(v) &&
  !Buffer.isBuffer(v) &&
  !(v instanceof Uint8Array);

/**
 * node:sqlite 不接受 boolean 与 undefined。
 * - undefined → null：与 better-sqlite3 一致（C++ 侧 `IsNull() || IsUndefined()` 都 bind_null）。
 * - boolean → 1/0：**这是宽容，不是对齐**。better-sqlite3 绑 boolean 是直接抛
 *   "SQLite3 can only bind numbers, strings, bigints, buffers, and null"，本项目没有这种调用（已 grep）；
 *   真出现了，在手机上写成 1/0 比整个进程崩掉更可挽回。
 */
function bindValue(v: unknown): unknown {
  if (v === undefined) return null;
  if (typeof v === 'boolean') return v ? 1 : 0;
  return v;
}

/**
 * 参数归一：
 * 1) 命名参数：better-sqlite3 收裸键（`{ limit: 5 }` 对上 `@limit`），node:sqlite 默认要求键带前缀 → 按 SQL 里的前缀补上；
 * 2) boolean → 1/0；3) undefined → null。
 * 只处理「一个普通对象当唯一参数」这种命名参数写法；本项目没有「对象同时又是位置参数」的用法。
 */
export function normalizeArgs(sql: string, args: unknown[]): unknown[] {
  const prefix = namedPrefixOf(sql);
  if (!prefix || args.length !== 1 || !isPlainObject(args[0])) {
    return args.map(bindValue);
  }
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(args[0])) {
    out[PREFIX_CHARS.some((c) => k.startsWith(c)) ? k : prefix + k] = bindValue(v);
  }
  return [out];
}

// ===========================================================================
// node:sqlite 包装
// ===========================================================================

export class NodeDb implements SqliteDb {
  private readonly raw: RawDb;
  private readonly errorCtor?: new (...args: never[]) => Error;
  private readonly backupFn?: BackupFn;
  /** 嵌套深度：0 表示不在事务里。 */
  private depth = 0;

  constructor(raw: RawDb, mod: Record<string, unknown>) {
    this.raw = raw;
    const err = mod['SqliteError'];
    const backup = mod['backup'];
    this.errorCtor = typeof err === 'function' ? (err as new (...a: never[]) => Error) : undefined;
    this.backupFn = typeof backup === 'function' ? (backup as BackupFn) : undefined;
  }

  get inTransaction(): boolean {
    return this.depth > 0;
  }

  prepare<Row = Record<string, unknown>>(sql: string): SqlStatement<Row> {
    const stmt = this.raw.prepare(sql);
    return {
      run: (...args: unknown[]) => stmt.run(...normalizeArgs(sql, args)),
      get: (...args: unknown[]) => stmt.get(...normalizeArgs(sql, args)) as Row | undefined,
      all: (...args: unknown[]) => stmt.all(...normalizeArgs(sql, args)) as Row[],
    };
  }

  exec(sql: string): void {
    this.raw.exec(sql);
  }

  /**
   * better-sqlite3 的 `pragma()`：默认把整批结果行原样返（`PRAGMA user_version` → `[{ user_version: 7 }]`），
   * 只有传 `{ simple: true }` 才只取首行首列。这两条都用探针实测过（不是凭文档记的）：
   *   pragma('user_version = 7') → []，pragma('user_version') → [{user_version:7}]，
   *   pragma('user_version', {simple:true}) → 7，pragma('busy_timeout = 5000') → [{timeout:5000}]。
   * 包装层一开始把它写成了“永远 simple”，于是同一个调用在手机后端返标量、家里后端返数组 ——
   * 今天生产代码只用写式（db.ts 那四句）没踩到，但这类“两边不一样”就是下一轮事故的种子。
   * 有些 pragma 不能 prepare（比如 `PRAGMA optimize`）会抛 → 退回 `exec`，保证设置照样生效（仅限 sqlite 错误）。
   */
  pragma(source: string, options?: { simple?: boolean }): unknown {
    const sql = `PRAGMA ${source}`;
    try {
      const rows = this.raw.prepare(sql).all() as Record<string, unknown>[];
      if (options?.simple !== true) return rows;
      const first = rows[0];
      const key = first === undefined ? undefined : Object.keys(first)[0];
      return key === undefined ? undefined : first[key];
    } catch (e) {
      if (!this.isSqliteError(e)) throw e;
      this.raw.exec(sql);
      return undefined;
    }
  }

  /**
   * 事务：外层 BEGIN/COMMIT，内层 SAVEPOINT（与 better-sqlite3 的嵌套语义一致）。
   * 出错一定回滚自己这一层再原样抛出；回滚本身失败不掩盖业务异常。
   * better-sqlite3 的默认事务类型是 deferred，所以 `transaction(fn)` 与 `.deferred` 用同一句 BEGIN。
   */
  transaction<T extends (...args: never[]) => unknown>(
    fn: T,
  ): T & { deferred: T; immediate: T; exclusive: T } {
    const make = (begin: string) =>
      ((...args: Parameters<T>) => {
        if (this.depth > 0) return this.inNested(fn, args);
        this.raw.exec(begin);
        this.depth = 1;
        try {
          const result = fn(...args) as ReturnType<T>;
          this.raw.exec('COMMIT');
          return result;
        } catch (e) {
          this.safeExec('ROLLBACK');
          throw e;
        } finally {
          this.depth = 0;
        }
      }) as unknown as T;

    const run = make('BEGIN');
    const tx = run as T & { deferred: T; immediate: T; exclusive: T };
    tx.deferred = make('BEGIN DEFERRED');
    tx.immediate = make('BEGIN IMMEDIATE');
    tx.exclusive = make('BEGIN EXCLUSIVE');
    return tx;
  }

  /** 已经在事务里：开一个 SAVEPOINT，失败只回滚到这一点。 */
  private inNested<T extends (...args: never[]) => unknown>(
    fn: T,
    args: Parameters<T>,
  ): ReturnType<T> {
    const sp = `hearth_sp_${this.depth}`;
    this.raw.exec(`SAVEPOINT ${sp}`);
    this.depth += 1;
    try {
      const result = fn(...args) as ReturnType<T>;
      this.raw.exec(`RELEASE ${sp}`);
      this.depth -= 1;
      return result;
    } catch (e) {
      this.safeExec(`ROLLBACK TO ${sp}`);
      this.safeExec(`RELEASE ${sp}`);
      this.depth -= 1;
      throw e;
    }
  }

  /**
   * 在线备份（`backup.ts` 用它做每日快照）。
   * 新版 node:sqlite 有 `backup(source, destination)`；没有就退化成 `VACUUM INTO`：
   * 同样是一致性快照，代价是目标文件必须不存在（所以先清掉上次崩溃留下的 .part）。
   */
  async backup(destination: string): Promise<unknown> {
    if (this.backupFn) {
      await this.backupFn(this.raw, destination);
      return undefined;
    }
    rmSync(destination, { force: true });
    this.raw.prepare('VACUUM INTO ?').run(destination);
    return undefined;
  }

  close(): void {
    this.raw.close();
  }

  private safeExec(sql: string): void {
    try {
      this.raw.exec(sql);
    } catch {
      // 回滚失败不再抛：让最初的异常继续往外走，诊断信息更有用
    }
  }

  /** 只认 node:sqlite 自己的错误类型，别把编程错误当 SQL 错误吞掉。 */
  private isSqliteError(e: unknown): boolean {
    const ctor = this.errorCtor;
    return typeof ctor === 'function' && e instanceof ctor;
  }
}

/** 打开选项。目前只用到 readonly，默认全部关闭（行为与不传参数时完全一致）。 */
export interface OpenOptions {
  /**
   * 只读打开：不写一个字节，也拿不到写锁。
   * 用途是存量排查——要在“迁移还没跑、新列还不存在”的老库上看数据，
   * 所以绝不能顺手把库升级了。node:sqlite 的后端里对应选项名是 `readOnly`（大小写不同）。
   */
  readonly?: boolean;
}

/** 打开 node:sqlite 后端；模块不可用给一句人话。 */
export function openNodeDb(path: string, options: OpenOptions = {}): NodeDb {
  const mod = loadModule('node:sqlite');
  const Ctor = mod?.['DatabaseSync'] as DatabaseCtor | undefined;
  if (!Ctor || !mod) throw new HearthError('sqlite_unavailable', NODE_SQLITE_MISSING);
  return new NodeDb(new Ctor(path, options.readonly === true ? { readOnly: true } : undefined), mod);
}

// ===========================================================================
// FTS5：探测与降级
// ===========================================================================

/**
 * 内置 SQLite 有没有编译 FTS5 + trigram 分词器。用临时表试一次就够。
 * `migrations.ts` 的 v1 里那段 `CREATE VIRTUAL TABLE memory_fts ... tokenize='trigram'`
 * 在缺件的 SQLite 上会直接抛异常，整个迁移就卡死。
 *
 * 参数只要求 `exec`，所以两种后端（以及测试里的裸库）都能直接传进来。
 */
export function ftsAvailable(db: { exec(sql: string): void }): boolean {
  try {
    db.exec(
      "CREATE VIRTUAL TABLE temp._hearth_fts_probe USING fts5(content, tags, tokenize='trigram')",
    );
    db.exec('DROP TABLE temp._hearth_fts_probe');
    return true;
  } catch {
    return false;
  }
}

/**
 * 从迁移脚本里摘掉 FTS 相关语句（虚拟表 + 引用它的触发器），其余建表与索引全部保留。
 * 只在 `HEARTH_SQLITE=node` 且 `ftsAvailable()` 为假时使用，默认路径永不进这里。
 *
 * 为什么敢用正则删：全库只有一张 FTS 表 `memory_fts`（已 grep），写法固定——
 * `CREATE VIRTUAL TABLE ... );` 收尾，触发器 `CREATE TRIGGER ... END;` 收尾；
 * 而且没有任何查询读它（记忆检索走 LIKE），摘掉后功能不变，只是没有全文索引。
 * 非 FTS 的触发器原样保留（回调里判断）。
 */
export function withoutFts(sql: string): string {
  const noVirtual = sql.replace(/CREATE\s+VIRTUAL\s+TABLE[^;]*?;\s*/gi, '');
  return noVirtual.replace(/CREATE\s+TRIGGER[\s\S]*?END;[ \t]*\n/gi, (block) =>
    /fts/i.test(block) ? '' : block,
  );
}

// ===========================================================================
// 出口
// ===========================================================================

/**
 * 按 `HEARTH_SQLITE` 选后端打开数据库。返回类型仍是 `Db`：全库只有这一处造库，
 * 其余代码都按 better-sqlite3 的类型写，转换只在这里做一次。
 * 两个后端都是 lazy 加载（见 `loadConstructor` 注释）：选错后端只会报一句人话，不会把模块加载弄崩。
 */
export function openSqlite(path: string, options: OpenOptions = {}): Db {
  if (sqliteBackend() === 'node') return openNodeDb(path, options) as unknown as Db;
  const Ctor = loadConstructor('better-sqlite3');
  if (!Ctor) throw new HearthError('sqlite_unavailable', BETTER_SQLITE_MISSING);
  // require 成功不等于能用：原生 .node 是在 new 的时候才去定位的。
  // 手机上“模块装上了但没编译成功”是最常见的一种（打包时会故意剔掉本机编译产物），
  // 不接住就只能看到 bindings 那十几行绝对路径，看不出应该设 HEARTH_SQLITE=node。
  try {
    return new Ctor(path, options.readonly === true ? { readonly: true } : undefined) as unknown as Db;
  } catch (err) {
    const firstLine = (err instanceof Error ? err.message : String(err)).split('\n')[0].trim();
    throw new HearthError(
      'sqlite_unavailable',
      `${BETTER_SQLITE_MISSING}\n原始错误：${firstLine || '（无）'}`,
    );
  }
}
