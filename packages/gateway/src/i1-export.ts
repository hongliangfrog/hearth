import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { classifyText } from '@hearth/privacy';
import type { ReplicaRow, Store } from '@hearth/store';

/**
 * 契约 I1：家里的副本 → ai_faminy_llm 的训练数据 inbox（contracts/i1/）。
 *
 * 一次导出 = 一个 hearth-YYYYMMDD[-n].jsonl（每行 hearth.i1/1）+ 同名 .manifest.json（hearth.i1-batch/1：条数、sha256、排除计数）。
 * 先写 .tmp 再改名，失败不留半个文件；游标（HLC）只在写成功后前移，所以重复跑不重复导出。
 *
 * 导什么（保守）：档案事实、提醒、事务、反馈（有 useful 的）、主人自己的笔记；按月汇总的收支（不导单笔）。
 * 不导：模型自己生成的（洞察、复盘、简报、对你的了解）、本机流水、屏幕 / 短信 / 通知原文（第三方内容）。
 * 分级：笔记、事实默认 private，其余 family；命中隐私规则的按规则升级；命中 secret 的整条不导（只计数）。
 */
export interface I1Options {
  /** 成员 id → ai_faminy_llm 的作者 id（MEMBER_RE）；键 'owner' 代表家里的管理员 */
  authors: Record<string, string>;
  ownerId: string;
  now?: Date;
  timezone?: string;
}

export interface I1Line {
  schema: 'hearth.i1/1';
  id: string;
  author: string;
  occurred_at: string;
  text: string;
  sensitivity: 'public' | 'family' | 'private';
  source: string;
  kind: 'note' | 'fact' | 'reminder' | 'txn_month' | 'feedback';
  exported_at: string;
  feedback?: { useful: boolean; target?: string };
}

export interface I1Excluded {
  secret: number;
  unmapped_author: number;
  empty: number;
  too_long: number;
}

const REC_KIND: Record<string, I1Line['kind']> = { fact: 'fact', reminder: 'reminder', matter: 'note', feedback: 'feedback' };
const DEFAULT_LEVEL: Record<I1Line['kind'], 'family' | 'private'> = { note: 'private', fact: 'private', reminder: 'family', txn_month: 'family', feedback: 'family' };
const NOTE_SOURCES = new Set(['note', 'owner', 'voice', 'capture']);
const LEVEL_ORDER = { public: 0, family: 1, private: 2, secret: 3 } as const;

const str = (v: unknown): string => (typeof v === 'string' ? v : '');
const num = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);
const iso = (ms: number) => new Date(ms).toISOString();
const hlcMs = (hlc: string) => hlc.slice(0, 13);

/** 纯函数：副本行 → I1 行 + 排除计数。导出供测试。 */
export function buildI1Lines(rows: Array<ReplicaRow & { memberId: string }>, opts: I1Options): { lines: I1Line[]; excluded: I1Excluded } {
  const now = (opts.now ?? new Date()).toISOString();
  const excluded: I1Excluded = { secret: 0, unmapped_author: 0, empty: 0, too_long: 0 };
  const lines: I1Line[] = [];
  const author = (memberId: string) => opts.authors[memberId] ?? (memberId === opts.ownerId ? opts.authors['owner'] : undefined);
  const push = (r: ReplicaRow & { memberId: string }, kind: I1Line['kind'], text: string, occurredMs: number, extra?: Partial<I1Line>, base?: 'family' | 'private') => {
    const a = author(r.memberId);
    if (!a) return void excluded.unmapped_author++;
    const t = text.trim();
    if (!t) return void excluded.empty++;
    if ([...t].length > 4000) return void excluded.too_long++; // 跳过不截断：截断可能截在敏感信息中间
    const c = classifyText(t);
    if (c.level === 'secret') return void excluded.secret++;
    let level: I1Line['sensitivity'] = base ?? DEFAULT_LEVEL[kind];
    if (c.level === 'private' && LEVEL_ORDER[level] < LEVEL_ORDER.private) level = 'private';
    lines.push({
      schema: 'hearth.i1/1',
      id: `hearth:${r.tbl === 'chunk' ? 'chunk' : kind === 'feedback' ? 'feedback' : 'rec'}:${r.pk.replace(/[^A-Za-z0-9:_#.-]/g, '_').slice(0, 120)}@${hlcMs(r.hlc)}`,
      author: a,
      occurred_at: iso(occurredMs),
      text: t,
      sensitivity: level,
      source: `hearth:${r.tbl}:${r.tbl === 'chunk' ? str(r.row['source']) || 'note' : str(r.row['kind'])}:${r.pk}`.slice(0, 170).replace(/\s/g, '_'),
      kind,
      exported_at: now,
      ...extra,
    });
  };

  const months = new Map<string, { cents: number; n: number; row: ReplicaRow & { memberId: string } }>();
  for (const r of rows) {
    if (r.tbl === 'audit') continue;
    if (r.tbl === 'chunk') {
      if (!NOTE_SOURCES.has(str(r.row['source']))) continue;
      const sens = str(r.row['sensitivity']);
      if (sens === 'secret') {
        excluded.secret++;
        continue;
      }
      push(r, 'note', [str(r.row['title']), str(r.row['text'])].filter(Boolean).join('：'), num(r.row['createdAt']) ?? Date.now(), {}, sens === 'family' || sens === 'public' ? 'family' : 'private');
      continue;
    }
    const kind = str(r.row['kind']);
    if (kind === 'txn') {
      const at = num(r.row['due']) ?? num(r.row['createdAt']) ?? 0;
      const cents = num(r.row['amountCents']);
      if (!at || cents === null) continue;
      const key = `${r.memberId}|${new Date(at).toISOString().slice(0, 7)}`;
      const m = months.get(key) ?? { cents: 0, n: 0, row: r };
      m.cents += Math.abs(cents);
      m.n++;
      if (r.hlc > m.row.hlc) m.row = r;
      months.set(key, m);
      continue;
    }
    const k = REC_KIND[kind];
    if (!k) continue;
    const title = str(r.row['title']);
    const body = str(r.row['body']);
    if (k === 'feedback') {
      const data = (r.row['data'] ?? {}) as Record<string, unknown>;
      if (typeof data['useful'] !== 'boolean') continue;
      push(r, 'feedback', title || body, num(r.row['createdAt']) ?? Date.now(), { feedback: { useful: data['useful'], ...(str(data['target']) ? { target: str(data['target']) } : {}) } });
      continue;
    }
    const occurred = k === 'reminder' ? num(r.row['due']) ?? num(r.row['createdAt']) : num(r.row['createdAt']);
    push(r, k, body && body !== title ? `${title}：${body}` : title, occurred ?? Date.now());
  }
  for (const [key, m] of months) {
    const month = key.split('|')[1] ?? '';
    const yuan = (m.cents / 100).toLocaleString('zh-CN', { maximumFractionDigits: 2 });
    const row = { ...m.row, pk: `txn-month-${month}`, row: { ...m.row.row, kind: 'txn_month' } };
    push(row, 'txn_month', `${month} 家庭记账合计 ${yuan} 元（共 ${m.n} 笔）`, Date.parse(`${month}-28T12:00:00Z`));
  }
  return { lines, excluded };
}

export interface I1ExportResult {
  file: string | null;
  count: number;
  excluded: I1Excluded;
  cursor: string | null;
}

const CURSOR_KEY = 'i1.cursor';

/** 从副本导出一批到 inboxDir。没有新内容时不写文件。 */
export function exportInbox(store: Store, householdId: string, inboxDir: string, opts: I1Options): I1ExportResult {
  const since = store.phoneHub.cursor(CURSOR_KEY) ?? '';
  const rows = store.phoneHub.rows(householdId, { sinceHlc: since || undefined, limit: 50_000 });
  const { lines, excluded } = buildI1Lines(rows, opts);
  const until = rows.length ? (rows[rows.length - 1]?.hlc ?? since) : since;
  if (lines.length === 0) {
    if (until && until !== since) store.phoneHub.setCursor(CURSOR_KEY, until);
    return { file: null, count: 0, excluded, cursor: until || null };
  }
  mkdirSync(inboxDir, { recursive: true });
  const now = opts.now ?? new Date();
  const day = now.toISOString().slice(0, 10).replace(/-/g, '');
  let file = `hearth-${day}.jsonl`;
  for (let n = 2; existsSync(join(inboxDir, file)); n++) file = `hearth-${day}-${n}.jsonl`;
  const data = Buffer.from(lines.map((l) => JSON.stringify(l)).join('\n') + '\n', 'utf8');
  const manifest = {
    schema: 'hearth.i1-batch/1',
    file,
    count: lines.length,
    sha256: createHash('sha256').update(data).digest('hex'),
    since: Number(since.slice(0, 13)) || 0,
    until: Number(until.slice(0, 13)) || 0,
    exported_at: now.toISOString(),
    excluded,
  };
  const target = join(inboxDir, file);
  const mpath = target.replace(/\.jsonl$/, '.manifest.json');
  writeFileSync(`${target}.tmp`, data, { mode: 0o600 });
  writeFileSync(`${mpath}.tmp`, JSON.stringify(manifest, null, 2) + '\n', { mode: 0o600 });
  // 先数据后清单：采集方以清单为准，只见数据没见清单就不收
  renameSync(`${target}.tmp`, target);
  renameSync(`${mpath}.tmp`, mpath);
  store.phoneHub.setCursor(CURSOR_KEY, until);
  return { file, count: lines.length, excluded, cursor: until };
}
