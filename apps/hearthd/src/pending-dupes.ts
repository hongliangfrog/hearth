/**
 * 存量重复待确认清单（R06 M0 / A-P0-3）。**全程只读**：不跑迁移、不写库、不改状态。
 *
 * 为什么要单独一份读法：去重逻辑（pendingKey）是 M0 新加的，而线上库可能还停在 v20
 * ——那时 `pending_action.dedupe_key` 这一列根本不存在，存量行也永远是 NULL。
 * 所以这里按「列在不在」两种情况读，键优先取库里存着的，取不到就用工具参数现算，
 * 这样同一份清单在迁移前、迁移后跑出来的结果一致。
 *
 * 合并 / 取消不在这里做：主人看完清单，用 `hearthd confirm approve|reject` 或 App 决定。
 */
import { HearthError } from '@hearth/core';
import type { Db } from '@hearth/store';
import { pendingKey } from '@hearth/mcp-server';

/** 一条还没过期的待确认（只取清单需要的字段，不 SELECT *）。 */
export interface PendingRowLite {
  id: string;
  householdId: string;
  memberId: string;
  tool: string;
  args: Record<string, unknown>;
  preview: string;
  createdAt: string;
  expiresAt: string;
  /** v21 之前的库没有这一列，统一读成 null。 */
  dedupeKey: string | null;
}

export interface DupeGroup {
  householdId: string;
  memberId: string;
  memberName: string;
  tool: string;
  key: string;
  /** 按创建时间从早到晚。第一是最初那条，后面是重复的。 */
  items: Array<{ id: string; preview: string; createdAt: string }>;
}

export interface DupesReport {
  /** 该库是否已经有 dedupe_key 列（false 表示 v21 还没生效，键是现算的）。 */
  dedupeColumn: boolean;
  /** 未过期的待确认总数。 */
  pendingCount: number;
  /** 语义键算不出来（该工具不去重）因而没参与分组的条数。 */
  skipped: number;
  /** 只有 2 条及以上的组。 */
  groups: DupeGroup[];
}

const COLS = ['id', 'household_id', 'member_id', 'tool', 'args_json', 'preview', 'created_at', 'expires_at'];

interface RawRow {
  id: string;
  household_id: string;
  member_id: string;
  tool: string;
  args_json: string;
  preview: string;
  created_at: string;
  expires_at: string;
  dedupe_key?: string | null;
}

/** 表里有没有 dedupe_key 列。老库上直接 SELECT 这一列会抛，所以先探一下。 */
export function hasDedupeColumn(db: Db): boolean {
  const cols = db.prepare<[], { name: string }>('PRAGMA table_info(pending_action)').all();
  return cols.some((c) => c.name === 'dedupe_key');
}

/** 未过期的待确认，按家庭、成员、创建时间排序（同一堆重复自然挨在一起）。 */
export function readPendingRows(db: Db): PendingRowLite[] {
  const withKey = hasDedupeColumn(db);
  const select = withKey ? [...COLS, 'dedupe_key'] : COLS;
  const rows = db
    .prepare<[string], RawRow>(
      `SELECT ${select.join(', ')} FROM pending_action
       WHERE status = 'pending' AND expires_at > ?
       ORDER BY household_id, member_id, tool, created_at`,
    )
    .all(new Date().toISOString());

  return rows.map((r) => {
    let args: Record<string, unknown> = {};
    try {
      const parsed = JSON.parse(r.args_json) as unknown;
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) args = parsed as Record<string, unknown>;
    } catch {
      /* 参数不是合法 JSON：当作算不出键，跳过分组，不猜 */
    }
    return {
      id: r.id,
      householdId: r.household_id,
      memberId: r.member_id,
      tool: r.tool,
      args,
      preview: r.preview,
      createdAt: r.created_at,
      expiresAt: r.expires_at,
      dedupeKey: withKey ? (r.dedupe_key ?? null) : null,
    };
  });
}

/** 语义键：库里存过的优先（那是当初创建时用的口径），没有就按现在的规则现算。 */
const keyOf = (row: PendingRowLite, timezone: string): string | undefined =>
  row.dedupeKey ?? pendingKey(row.tool, row.args, timezone);

/** 按「同一成员 + 同一工具 + 同一语义键」分组，只留下 2 条及以上的。 */
export function findDupes(
  rows: PendingRowLite[],
  timezoneOf: (householdId: string) => string,
  memberNames: Map<string, string>,
): DupeGroup[] {
  // 键先算一遍存下来：每行只解析一次，分组时也不再重复算
  const keyed = new Map<string, { key: string; rows: PendingRowLite[] }>();
  for (const row of rows) {
    const key = keyOf(row, timezoneOf(row.householdId));
    if (key === undefined) continue;
    const id = `${row.householdId}\u0000${row.memberId}\u0000${row.tool}\u0000${key}`;
    const bucket = keyed.get(id);
    if (bucket) bucket.rows.push(row);
    else keyed.set(id, { key, rows: [row] });
  }

  return [...keyed.values()]
    .filter((g) => g.rows.length >= 2)
    .map((g) => {
      const [householdId, memberId, tool, key] = splitId(g);
      const sorted = [...g.rows].sort((a, b) => a.createdAt.localeCompare(b.createdAt));
      return {
        householdId,
        memberId,
        memberName: memberNames.get(memberId) ?? memberId,
        tool,
        key,
        items: sorted.map((r) => ({ id: r.id, preview: r.preview, createdAt: r.createdAt })),
      };
    })
    .sort((a, b) => b.items.length - a.items.length || a.tool.localeCompare(b.tool) || a.key.localeCompare(b.key));
}

/** 从分组键里取回四段；键本身可能含冒号，所以最后一段不分割。 */
function splitId(g: { key: string; rows: PendingRowLite[] }): [string, string, string, string] {
  const row = g.rows[0];
  if (!row) throw new HearthError('invalid_state', '空的重复组');
  return [row.householdId, row.memberId, row.tool, g.key];
}

/** 整份清单：读库 → 分组 → 带上「列在不在」的说明。 */
export function scanDupes(db: Db): DupesReport {
  const rows = readPendingRows(db);
  const zones = new Map(
    db.prepare<[], { id: string; timezone: string }>('SELECT id, timezone FROM household').all().map((h) => [h.id, h.timezone]),
  );
  const names = new Map(
    db.prepare<[], { id: string; name: string }>('SELECT id, name FROM member').all().map((m) => [m.id, m.name]),
  );
  const fallback = (householdId: string): string => zones.get(householdId) ?? 'UTC';
  const groups = findDupes(rows, fallback, names);
  const keyed = rows.filter((r) => keyOf(r, fallback(r.householdId)) !== undefined).length;
  return {
    dedupeColumn: hasDedupeColumn(db),
    pendingCount: rows.length,
    skipped: rows.length - keyed,
    groups,
  };
}

/** 打印给人看的那段文字。重复一条都不自动处理，只报现状与下一步。 */
export function renderDupes(report: DupesReport, dbPath: string): string {
  const lines: string[] = [];
  lines.push(`库：${dbPath}`);
  lines.push(
    report.dedupeColumn
      ? '去重列：已有（v21 已生效，优先按库里存的语义键分组）'
      : '去重列：还没有（v21 尚未生效，语义键按当前规则现算，结果一样）',
  );
  lines.push(`未过期待确认：${report.pendingCount} 条，其中可去重的工具 ${report.pendingCount - report.skipped} 条（其余不做去重）`);
  if (report.groups.length === 0) {
    lines.push('没有重复的待确认，不需要清理。');
    return lines.join('\n');
  }
  lines.push(`重复组：${report.groups.length}`);
  for (const g of report.groups) {
    lines.push('');
    lines.push(`· ${g.tool}｜成员：${g.memberName}｜键：${g.key}｜共 ${g.items.length} 条`);
    for (const it of g.items) lines.push(`    ${it.id}  ${it.createdAt}  ${it.preview}`);
  }
  lines.push('');
  lines.push('本命令只读，没有改动任何数据。要留哪条由你定：');
  lines.push('  hearthd confirm approve <确认ID>   批准执行');
  lines.push('  hearthd confirm reject <确认ID>    取消（保留的那条留着即可）');
  return lines.join('\n');
}
