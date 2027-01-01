import { newId } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/**
 * 管家日志的动作类型（docs/BUTLER_UPGRADE.md 3.3）。
 * 新增类型：在这里加一项即可，界面按 kind 选图标，未知类型用通用图标。
 */
export type JournalKind =
  | 'txn.recorded' // 自动记账
  | 'matter.created' // 识别出新事务 / 智能体建了事务
  | 'matter.refined' // 模型把随手交代的待办细化为结构化事务
  | 'matter.closed' // 事务结案（签收、还款成功、用户或智能体标记完成）
  | 'nudge.sent' // 推送投放到手机
  | 'insight' // 洞察（重复扣款、支出异常）
  | 'goal.progress' // 目标进展
  | 'capture' // 用户随手交给管家的内容
  | 'reminder.created' // 智能体建了提醒
  | 'matter.progress' // 事务推进：交接、等外部、要决定、下一步（docs/TAKEOVER.md 3.1）
  | 'task.done' // 后台任务完成
  | 'advice.published' // 专家建议发布了一个新版本（R06 M7，不可撤销）
  | 'trait.learned' // 记下 / 推测了一条对主人的了解
  | 'review' // 写了一份复盘
  | 'media.analyzed' // 分析了一批截图 / 照片
  | 'engine.fallback' // 引擎连续失败，暂时改由备用引擎干活（需求 2.1）
  | 'replication.conflict'; // 两核同步时同一字段被双方同时改动，已保留较新的（docs/R05_PLAN.md W13）

/**
 * 撤销所需的信息（docs/CAPABILITY_GAPS.md 10）：
 * - txn：删除这笔自动记账；
 * - matter_close：把结案的事务重新打开；
 * - matter_create：把新建的事务标记为不用管了；
 * - memory：删除这条记忆；
 * - fact_patch：把账本事实恢复到纠正前的快照。
 */
export type JournalUndo =
  | { type: 'txn'; txnId: string }
  | { type: 'matter_close'; matterId: string }
  | { type: 'matter_create'; matterId: string }
  | { type: 'matter_ledger'; matterId: string; before: Record<string, string | null> }
  | { type: 'memory'; memoryId: string }
  | { type: 'reminder'; reminderId: string }
  | {
      type: 'fact_patch';
      factId: string;
      before: {
        title: string;
        dueAt: string | null;
        attrs: Record<string, unknown>;
        confidence: number;
        verifiedAt: string | null;
        status: 'active' | 'archived';
      };
    };

export interface JournalEntry {
  id: string;
  actor: string;
  kind: JournalKind;
  summary: string;
  matterId: string | null;
  goalId: string | null;
  createdAt: string;
  /** 可撤销时的撤销信息；已撤销或不可撤销时为 null */
  undo: JournalUndo | null;
  undoneAt: string | null;
}

interface Row {
  id: string;
  actor: string;
  kind: JournalKind;
  summary: string;
  matter_id: string | null;
  goal_id: string | null;
  created_at: string;
  undo_json: string | null;
  undone_at: string | null;
}

const toEntry = (r: Row): JournalEntry => ({
  id: r.id,
  actor: r.actor,
  kind: r.kind,
  summary: r.summary,
  matterId: r.matter_id,
  goalId: r.goal_id,
  createdAt: r.created_at,
  undo: r.undo_json && !r.undone_at ? (JSON.parse(r.undo_json) as JournalUndo) : null,
  undoneAt: r.undone_at,
});

const COLS = 'id, actor, kind, summary, matter_id, goal_id, created_at, undo_json, undone_at';

export class JournalRepo {
  constructor(private readonly db: Db) {}

  add(
    scope: Scope,
    input: {
      actor?: string;
      kind: JournalKind;
      summary: string;
      matterId?: string | null;
      goalId?: string | null;
      at?: Date;
      undo?: JournalUndo;
    },
  ): JournalEntry {
    const entry: JournalEntry = {
      id: newId('jnl'),
      actor: input.actor ?? 'butler',
      kind: input.kind,
      summary: input.summary.slice(0, 300),
      matterId: input.matterId ?? null,
      goalId: input.goalId ?? null,
      createdAt: (input.at ?? new Date()).toISOString(),
      undo: input.undo ?? null,
      undoneAt: null,
    };
    this.db
      .prepare(
        `INSERT INTO butler_log (id, household_id, owner_member_id, actor, kind, summary, matter_id, goal_id, created_at, undo_json)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        entry.id,
        scope.householdId,
        scope.memberId,
        entry.actor,
        entry.kind,
        entry.summary,
        entry.matterId,
        entry.goalId,
        entry.createdAt,
        entry.undo ? JSON.stringify(entry.undo) : null,
      );
    return entry;
  }

  get(scope: Scope, id: string): JournalEntry | undefined {
    const r = this.db
      .prepare<
        [string, string, string],
        Row
      >(`SELECT ${COLS} FROM butler_log WHERE id = ? AND household_id = ? AND owner_member_id = ?`)
      .get(id, scope.householdId, scope.memberId);
    return r ? toEntry(r) : undefined;
  }

  /** 标记已撤销（只能撤销一次）。 */
  markUndone(scope: Scope, id: string, at = new Date()): boolean {
    return (
      this.db
        .prepare(
          'UPDATE butler_log SET undone_at = ? WHERE id = ? AND household_id = ? AND owner_member_id = ? AND undo_json IS NOT NULL AND undone_at IS NULL',
        )
        .run(at.toISOString(), id, scope.householdId, scope.memberId).changes > 0
    );
  }

  /** 区间内的日志，新的在前。 */
  list(scope: Scope, from: Date, to: Date, limit = 200): JournalEntry[] {
    return this.db
      .prepare<[string, string, string, string, number], Row>(
        `SELECT ${COLS} FROM butler_log
         WHERE household_id = ? AND owner_member_id = ? AND created_at >= ? AND created_at < ?
         ORDER BY created_at DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, from.toISOString(), to.toISOString(), limit)
      .map(toEntry);
  }

  /** 区间内按类型计数（晚间汇报、“昨天帮你做了什么”）。 */
  counts(scope: Scope, from: Date, to: Date): Partial<Record<JournalKind, number>> {
    const rows = this.db
      .prepare<[string, string, string, string], { kind: JournalKind; n: number }>(
        `SELECT kind, COUNT(*) AS n FROM butler_log
         WHERE household_id = ? AND owner_member_id = ? AND created_at >= ? AND created_at < ? AND undone_at IS NULL GROUP BY kind`,
      )
      .all(scope.householdId, scope.memberId, from.toISOString(), to.toISOString());
    return Object.fromEntries(rows.map((r) => [r.kind, r.n]));
  }

  /** 某目标在区间内的进展记录（周报用）。 */
  goalProgress(householdId: string, goalId: string, from: Date, to: Date): JournalEntry[] {
    return this.db
      .prepare<[string, string, string, string], Row>(
        `SELECT ${COLS} FROM butler_log
         WHERE household_id = ? AND goal_id = ? AND kind = 'goal.progress' AND created_at >= ? AND created_at < ?
         ORDER BY created_at DESC LIMIT 20`,
      )
      .all(householdId, goalId, from.toISOString(), to.toISOString())
      .map(toEntry);
  }
}

/**
 * 把按类型计数变成一句人话，例如“记了 5 笔账、跟进了 2 件新的事、结案 1 件”。
 * 没有值得说的动作时返回 undefined（推送只是投放，不算“做了事”）。
 */
export function describeCounts(c: Partial<Record<JournalKind, number>>): string | undefined {
  const parts: string[] = [];
  if (c['txn.recorded']) parts.push(`记了 ${c['txn.recorded']} 笔账`);
  if (c['matter.created']) parts.push(`跟进了 ${c['matter.created']} 件新的事`);
  if (c['matter.progress']) parts.push(`推进了 ${c['matter.progress']} 件`);
  if (c['matter.closed']) parts.push(`结案 ${c['matter.closed']} 件`);
  if (c['insight']) parts.push(`发现 ${c['insight']} 处需要注意的地方`);
  if (c['goal.progress']) parts.push(`记录了 ${c['goal.progress']} 条目标进展`);
  if (c['capture']) parts.push(`收下 ${c['capture']} 条你交代的内容`);
  if (c['task.done']) parts.push(`办完 ${c['task.done']} 件交代的事`);
  return parts.length ? parts.join('、') : undefined;
}
