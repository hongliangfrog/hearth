import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/*
 * 计划（docs/BENCHMARK_MUSE.md M1）：主人说出一个要花一段时间才能达成的结果，管家拆成里程碑，
 * 每次工作时照着推进、记进展，里程碑完成时告诉主人。
 * 与“事务”的区别：事务是几天内要办完的一件事；计划是几周到几个月的目标，包含很多件事。
 */

export type PlanStatus = 'active' | 'paused' | 'done' | 'dropped';

export interface PlanMilestone {
  title: string;
  /** 本地日期 YYYY-MM-DD */
  due: string | null;
  done: boolean;
  doneAt: string | null;
}

export interface PlanProgress {
  at: string;
  note: string;
}

export interface Plan {
  id: string;
  title: string;
  why: string | null;
  goalId: string | null;
  status: PlanStatus;
  milestones: PlanMilestone[];
  /** 进展记录（按时间正序，最多保留 50 条） */
  progress: PlanProgress[];
  /** 管家定的下一步 */
  next: string | null;
  createdAt: string;
  updatedAt: string;
}

interface Row {
  id: string;
  title: string;
  why: string | null;
  goal_id: string | null;
  status: PlanStatus;
  milestones_json: string;
  progress_json: string;
  next: string | null;
  created_at: string;
  updated_at: string;
}

const COLS =
  'id, title, why, goal_id, status, milestones_json, progress_json, next, created_at, updated_at';

const toPlan = (r: Row): Plan => ({
  id: r.id,
  title: r.title,
  why: r.why,
  goalId: r.goal_id,
  status: r.status,
  milestones: JSON.parse(r.milestones_json) as PlanMilestone[],
  progress: JSON.parse(r.progress_json) as PlanProgress[],
  next: r.next,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

const MAX_MILESTONES = 12;
const MAX_PROGRESS = 50;

export class PlanRepo {
  constructor(private readonly db: Db) {}

  create(
    scope: Scope,
    input: {
      title: string;
      why?: string;
      goalId?: string;
      milestones: Array<{ title: string; due: string | null }>;
      next?: string;
    },
  ): Plan {
    const now = nowIso();
    const row: Row = {
      id: newId('pln'),
      title: input.title.trim().slice(0, 60),
      why: input.why?.trim().slice(0, 200) || null,
      goal_id: input.goalId ?? null,
      status: 'active',
      milestones_json: JSON.stringify(
        input.milestones
          .slice(0, MAX_MILESTONES)
          .map((m) => ({ title: m.title.slice(0, 60), due: m.due, done: false, doneAt: null })),
      ),
      progress_json: '[]',
      next: input.next?.trim().slice(0, 120) || null,
      created_at: now,
      updated_at: now,
    };
    this.db
      .prepare(
        `INSERT INTO plan (id, household_id, owner_member_id, title, why, goal_id, status, milestones_json, progress_json, next, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        row.id,
        scope.householdId,
        scope.memberId,
        row.title,
        row.why,
        row.goal_id,
        row.status,
        row.milestones_json,
        row.progress_json,
        row.next,
        now,
        now,
      );
    return toPlan(row);
  }

  get(scope: Scope, id: string): Plan | undefined {
    const r = this.db
      .prepare<
        [string, string, string],
        Row
      >(`SELECT ${COLS} FROM plan WHERE id = ? AND household_id = ? AND owner_member_id = ?`)
      .get(id, scope.householdId, scope.memberId);
    return r ? toPlan(r) : undefined;
  }

  list(scope: Scope, status: PlanStatus | 'all' = 'active'): Plan[] {
    const where = status === 'all' ? '' : 'AND status = @status';
    return this.db
      .prepare<
        Record<string, unknown>,
        Row
      >(`SELECT ${COLS} FROM plan WHERE household_id = @h AND owner_member_id = @m ${where} ORDER BY updated_at DESC LIMIT 50`)
      .all({ h: scope.householdId, m: scope.memberId, status })
      .map(toPlan);
  }

  /**
   * 推进计划：勾选 / 重新打开里程碑、追加里程碑、写进展、改下一步、改状态。
   * 所有里程碑都完成时自动标记为 done。返回更新后的计划与本次新完成的里程碑。
   */
  update(
    scope: Scope,
    id: string,
    patch: {
      complete?: number[];
      reopen?: number[];
      addMilestones?: Array<{ title: string; due: string | null }>;
      progress?: string;
      next?: string;
      status?: PlanStatus;
    },
  ): { plan: Plan; completed: PlanMilestone[] } | undefined {
    const cur = this.get(scope, id);
    if (!cur) return undefined;
    const now = nowIso();
    const milestones = cur.milestones.map((m) => ({ ...m }));
    const completed: PlanMilestone[] = [];
    for (const i of patch.complete ?? []) {
      const m = milestones[i];
      if (m && !m.done) {
        m.done = true;
        m.doneAt = now;
        completed.push(m);
      }
    }
    for (const i of patch.reopen ?? []) {
      const m = milestones[i];
      if (m) {
        m.done = false;
        m.doneAt = null;
      }
    }
    for (const m of patch.addMilestones ?? []) {
      if (milestones.length >= MAX_MILESTONES) break;
      milestones.push({ title: m.title.slice(0, 60), due: m.due, done: false, doneAt: null });
    }
    const progress = patch.progress?.trim()
      ? [...cur.progress, { at: now, note: patch.progress.trim().slice(0, 200) }].slice(
          -MAX_PROGRESS,
        )
      : cur.progress;
    let status = patch.status ?? cur.status;
    // 全部里程碑完成 → 计划完成（主人明确要求别的状态时除外）
    if (
      !patch.status &&
      status === 'active' &&
      milestones.length > 0 &&
      milestones.every((m) => m.done)
    )
      status = 'done';
    const next = patch.next === undefined ? cur.next : patch.next.trim().slice(0, 120) || null;
    this.db
      .prepare(
        'UPDATE plan SET status = ?, milestones_json = ?, progress_json = ?, next = ?, updated_at = ? WHERE id = ?',
      )
      .run(status, JSON.stringify(milestones), JSON.stringify(progress), next, now, id);
    const plan = this.get(scope, id);
    return plan ? { plan, completed } : undefined;
  }
}
