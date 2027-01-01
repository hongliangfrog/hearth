import {
  copyFileSync,
  existsSync,
  mkdirSync,
  readdirSync,
  renameSync,
  rmSync,
  statSync,
} from 'node:fs';
import { join } from 'node:path';
import type { Db } from './db.js';

/*
 * 本地备份（docs/CAPABILITY_GAPS.md 12）：SQLite 在线备份到指定目录，按天轮转。
 * - 使用 better-sqlite3 的在线备份，服务运行中也能得到一致的快照；
 * - 文件名 hearth-YYYYMMDD-HHmmss.db，保留最近 keep 份；
 * - 备份目录建议放在另一块盘 / NAS 挂载点；异地加密同步交给外部工具（restic、rclone）。
 */

const PREFIX = 'hearth-';
const SUFFIX = '.db';

export interface BackupInfo {
  file: string;
  path: string;
  size: number;
  createdAt: string;
}

const stamp = (d: Date) => d.toISOString().replace(/[-:]/g, '').replace('T', '-').slice(0, 15);

export async function backupDatabase(
  db: Db,
  dir: string,
  keep = 7,
  now = new Date(),
): Promise<BackupInfo> {
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  const file = `${PREFIX}${stamp(now)}${SUFFIX}`;
  const path = join(dir, file);
  const tmp = `${path}.part`;
  await db.backup(tmp);
  renameSync(tmp, path);
  pruneBackups(dir, keep);
  const st = statSync(path);
  return { file, path, size: st.size, createdAt: now.toISOString() };
}

export function listBackups(dir: string): BackupInfo[] {
  if (!existsSync(dir)) return [];
  return readdirSync(dir)
    .filter((f) => f.startsWith(PREFIX) && f.endsWith(SUFFIX))
    .sort()
    .reverse()
    .map((f) => {
      const p = join(dir, f);
      const st = statSync(p);
      return { file: f, path: p, size: st.size, createdAt: st.mtime.toISOString() };
    });
}

export function pruneBackups(dir: string, keep: number): number {
  const old = listBackups(dir).slice(Math.max(1, keep));
  for (const b of old) rmSync(b.path, { force: true });
  return old.length;
}

/**
 * 从备份恢复：必须在服务停止时执行。当前库先改名为 .before-restore 保留一份，再复制备份。
 * WAL / SHM 文件一并移走，避免旧日志回放到新库。
 */
export function restoreDatabase(backupPath: string, dbPath: string): { previous: string | null } {
  if (!existsSync(backupPath)) throw new Error(`备份不存在：${backupPath}`);
  let previous: string | null = null;
  if (existsSync(dbPath)) {
    previous = `${dbPath}.before-restore-${stamp(new Date())}`;
    renameSync(dbPath, previous);
  }
  for (const ext of ['-wal', '-shm']) {
    if (existsSync(dbPath + ext)) rmSync(dbPath + ext, { force: true });
  }
  copyFileSync(backupPath, dbPath);
  return { previous };
}
