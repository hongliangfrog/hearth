import { newId, nowIso } from '@hearth/core';
import type { Repeat } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/** 定时任务（docs/BENCHMARK.md T1）：到点生成一个后台任务交给管家执行。 */
export interface Routine {
  id: string;
  title: string;
  prompt: string;
  repeat: Repeat;
  nextAt: string;
  lastRunAt: string | null;
  active: boolean;
  createdAt: string;
}

interface Row {
  id: string;
  household_id: string;
  member_id: string;
  title: string;
  prompt: string;
  repeat: Repeat;
  next_at: string;
  last_run_at: string | null;
  active: number;
  created_at: string;
}

const toRoutine = (r: Row): Routine => ({
  id: r.id,
  title: r.title,
  prompt: r.prompt,
  repeat: r.repeat,
  nextAt: r.next_at,
  lastRunAt: r.last_run_at,
  active: r.active === 1,
  createdAt: r.created_at,
});

const COLS =
  'id, household_id, member_id, title, prompt, repeat, next_at, last_run_at, active, created_at';

export class RoutineRepo {
  constructor(private readonly db: Db) {}

  create(
    scope: Scope,
    input: { title: string; prompt: string; repeat: Repeat; nextAt: Date },
  ): Routine {
    const row: Row = {
      id: newId('rtn'),
      household_id: scope.householdId,
      member_id: scope.memberId,
      title: input.title.trim().slice(0, 60),
      prompt: input.prompt.trim().slice(0, 2000),
      repeat: input.repeat,
      next_at: input.nextAt.toISOString(),
      last_run_at: null,
      active: 1,
      created_at: nowIso(),
    };
    this.db
      .prepare(
        `INSERT INTO routine (${COLS}) VALUES (@id, @household_id, @member_id, @title, @prompt, @repeat, @next_at, @last_run_at, @active, @created_at)`,
      )
      .run(row);
    return toRoutine(row);
  }

  list(scope: Scope, includeInactive = false): Routine[] {
    return this.db
      .prepare<[string, string], Row>(
        `SELECT ${COLS} FROM routine WHERE household_id = ? AND member_id = ? ${includeInactive ? '' : 'AND active = 1'} ORDER BY next_at`,
      )
      .all(scope.householdId, scope.memberId)
      .map(toRoutine);
  }

  cancel(scope: Scope, id: string): boolean {
    return (
      this.db
        .prepare(
          'UPDATE routine SET active = 0 WHERE id = ? AND household_id = ? AND member_id = ?',
        )
        .run(id, scope.householdId, scope.memberId).changes > 0
    );
  }

  /** 到点的定时任务（跨成员）。 */
  due(now: Date, limit = 20): Array<Routine & { householdId: string; memberId: string }> {
    return this.db
      .prepare<[string, number], Row>(
        `SELECT ${COLS} FROM routine WHERE active = 1 AND next_at <= ? ORDER BY next_at LIMIT ?`,
      )
      .all(now.toISOString(), limit)
      .map((r) => ({ ...toRoutine(r), householdId: r.household_id, memberId: r.member_id }));
  }

  /** 执行后推进到下一次；不重复的执行一次后停用。 */
  advance(id: string, ranAt: Date, next: Date | null): void {
    this.db
      .prepare(
        'UPDATE routine SET last_run_at = ?, next_at = COALESCE(?, next_at), active = ? WHERE id = ?',
      )
      .run(ranAt.toISOString(), next?.toISOString() ?? null, next ? 1 : 0, id);
  }
}
