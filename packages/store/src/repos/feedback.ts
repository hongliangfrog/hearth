import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/*
 * 越用越准（docs/LEAP.md 第 4 节）：管家动作与推送的反馈。
 * 显式：主人点“有用 / 没用 / 别再这样”；隐式：推送被点开、被忽略、动作被撤销。
 * 管家每周复盘时读取汇总，自己修改做事规矩。
 */

export type FeedbackTarget = 'journal' | 'nudge' | 'outbox';
export type FeedbackSignal = 'useful' | 'useless' | 'never' | 'opened' | 'ignored' | 'undone';

export const EXPLICIT_SIGNALS: readonly FeedbackSignal[] = ['useful', 'useless', 'never'];
export const IMPLICIT_SIGNALS: readonly FeedbackSignal[] = ['opened', 'ignored', 'undone'];

export interface ActionFeedback {
  id: string;
  targetType: FeedbackTarget;
  targetId: string;
  kind: string | null;
  signal: FeedbackSignal;
  note: string | null;
  createdAt: string;
}

export interface FeedbackSummary {
  /** 按动作类别（journal kind / nudge category）汇总 */
  byKind: Array<{
    kind: string;
    useful: number;
    useless: number;
    never: number;
    opened: number;
    ignored: number;
    undone: number;
  }>;
  /** 主人写了说明的反馈（最有价值，原样交给管家） */
  notes: Array<{ kind: string | null; signal: FeedbackSignal; note: string; at: string }>;
  total: number;
}

interface Row {
  id: string;
  target_type: FeedbackTarget;
  target_id: string;
  kind: string | null;
  signal: FeedbackSignal;
  note: string | null;
  created_at: string;
}

const toFeedback = (r: Row): ActionFeedback => ({
  id: r.id,
  targetType: r.target_type,
  targetId: r.target_id,
  kind: r.kind,
  signal: r.signal,
  note: r.note,
  createdAt: r.created_at,
});

export class ActionFeedbackRepo {
  constructor(private readonly db: Db) {}

  /**
   * 记一条反馈。同一目标的同一信号只记一次（重复点“没用”不重复计数）；
   * 显式反馈互斥：改成“有用”时删掉之前的“没用 / 别再这样”。
   */
  add(
    scope: Scope,
    input: {
      targetType: FeedbackTarget;
      targetId: string;
      kind?: string | null;
      signal: FeedbackSignal;
      note?: string | null;
    },
  ): ActionFeedback {
    const row: Row = {
      id: newId('afb'),
      target_type: input.targetType,
      target_id: input.targetId,
      kind: input.kind ?? null,
      signal: input.signal,
      note: input.note?.trim().slice(0, 300) || null,
      created_at: nowIso(),
    };
    this.db.transaction(() => {
      if (EXPLICIT_SIGNALS.includes(input.signal)) {
        this.db
          .prepare(
            `DELETE FROM action_feedback WHERE household_id = ? AND member_id = ? AND target_type = ? AND target_id = ?
             AND signal IN ('useful','useless','never')`,
          )
          .run(scope.householdId, scope.memberId, input.targetType, input.targetId);
      }
      this.db
        .prepare(
          `INSERT INTO action_feedback (id, household_id, member_id, target_type, target_id, kind, signal, note, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT (member_id, target_type, target_id, signal) DO UPDATE SET note = COALESCE(excluded.note, note)`,
        )
        .run(
          row.id,
          scope.householdId,
          scope.memberId,
          row.target_type,
          row.target_id,
          row.kind,
          row.signal,
          row.note,
          row.created_at,
        );
    })();
    return toFeedback(row);
  }

  /** 某个目标当前的显式反馈（界面回显按钮状态）。 */
  verdictOf(
    scope: Scope,
    targetType: FeedbackTarget,
    targetId: string,
  ): FeedbackSignal | undefined {
    return this.db
      .prepare<[string, string, string, string], { signal: FeedbackSignal }>(
        `SELECT signal FROM action_feedback WHERE household_id = ? AND member_id = ? AND target_type = ? AND target_id = ?
         AND signal IN ('useful','useless','never') LIMIT 1`,
      )
      .get(scope.householdId, scope.memberId, targetType, targetId)?.signal;
  }

  /** 一批目标的显式反馈（日志列表一次查完）。 */
  verdicts(scope: Scope, targetType: FeedbackTarget, ids: string[]): Map<string, FeedbackSignal> {
    const out = new Map<string, FeedbackSignal>();
    if (ids.length === 0) return out;
    const marks = ids.map(() => '?').join(',');
    const rows = this.db
      .prepare<unknown[], { target_id: string; signal: FeedbackSignal }>(
        `SELECT target_id, signal FROM action_feedback WHERE household_id = ? AND member_id = ? AND target_type = ?
         AND signal IN ('useful','useless','never') AND target_id IN (${marks})`,
      )
      .all(scope.householdId, scope.memberId, targetType, ...ids);
    for (const r of rows) out.set(r.target_id, r.signal);
    return out;
  }

  list(scope: Scope, since: Date, limit = 500): ActionFeedback[] {
    return this.db
      .prepare<[string, string, string, number], Row>(
        `SELECT id, target_type, target_id, kind, signal, note, created_at FROM action_feedback
         WHERE household_id = ? AND member_id = ? AND created_at >= ? ORDER BY created_at DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, since.toISOString(), limit)
      .map(toFeedback);
  }

  summary(scope: Scope, since: Date): FeedbackSummary {
    const items = this.list(scope, since, 2000);
    const by = new Map<string, FeedbackSummary['byKind'][number]>();
    for (const f of items) {
      const k = f.kind ?? f.targetType;
      const s = by.get(k) ?? {
        kind: k,
        useful: 0,
        useless: 0,
        never: 0,
        opened: 0,
        ignored: 0,
        undone: 0,
      };
      s[f.signal]++;
      by.set(k, s);
    }
    return {
      byKind: [...by.values()].sort(
        (a, b) => b.useless + b.never + b.ignored - (a.useless + a.never + a.ignored),
      ),
      notes: items
        .filter((f) => f.note)
        .slice(0, 30)
        .map((f) => ({ kind: f.kind, signal: f.signal, note: f.note ?? '', at: f.createdAt })),
      total: items.length,
    };
  }

  /**
   * 推送被忽略率（L4.5 主动性自动校准）：since 之后投放的推送里，
   * 被明确点开或给了显式反馈的比例的反面。样本太少时返回 undefined。
   */
  ignoreRate(scope: Scope, since: Date): number | undefined {
    const r = this.db
      .prepare<[string, string, string], { opened: number; ignored: number }>(
        `SELECT SUM(signal = 'opened') AS opened, SUM(signal = 'ignored') AS ignored FROM action_feedback
         WHERE household_id = ? AND member_id = ? AND created_at >= ? AND target_type IN ('nudge','outbox')`,
      )
      .get(scope.householdId, scope.memberId, since.toISOString());
    const opened = r?.opened ?? 0;
    const ignored = r?.ignored ?? 0;
    if (opened + ignored < 8) return undefined;
    return ignored / (opened + ignored);
  }
}
