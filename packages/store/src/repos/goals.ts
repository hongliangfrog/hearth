import { nowIso } from '@hearth/core';
import type { Db } from '../db.js';

export type GoalTier = 'focus' | 'watch' | 'dormant';

/** 目标层级调整（用户在手机上改的，不改宪章文件）。 */
export class GoalOverrideRepo {
  constructor(private readonly db: Db) {}

  get(householdId: string, goalId: string): { tier?: GoalTier } | undefined {
    const row = this.db
      .prepare<
        [string, string],
        { tier: GoalTier | null }
      >('SELECT tier FROM goal_override WHERE household_id = ? AND goal_id = ?')
      .get(householdId, goalId);
    return row ? { tier: row.tier ?? undefined } : undefined;
  }

  set(householdId: string, goalId: string, tier: GoalTier, by: string): void {
    this.db
      .prepare(
        `INSERT INTO goal_override (household_id, goal_id, tier, updated_by, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT (household_id, goal_id) DO UPDATE SET tier = excluded.tier, updated_by = excluded.updated_by, updated_at = excluded.updated_at`,
      )
      .run(householdId, goalId, tier, by, nowIso());
  }

  clear(householdId: string, goalId: string): void {
    this.db
      .prepare('DELETE FROM goal_override WHERE household_id = ? AND goal_id = ?')
      .run(householdId, goalId);
  }
}

/** 能力评测得分。 */
export class CapabilityScoreRepo {
  constructor(private readonly db: Db) {}

  get(
    capability: string,
  ): { score: number; evaluatedWith: string; evaluatedAt: string } | undefined {
    const row = this.db
      .prepare<
        [string],
        { score: number; evaluated_with: string; evaluated_at: string }
      >('SELECT score, evaluated_with, evaluated_at FROM capability_score WHERE capability = ?')
      .get(capability);
    return row
      ? { score: row.score, evaluatedWith: row.evaluated_with, evaluatedAt: row.evaluated_at }
      : undefined;
  }

  record(capability: string, score: number, evaluatedWith: string, detail?: unknown): void {
    this.db
      .prepare(
        `INSERT INTO capability_score (capability, score, evaluated_with, detail_json, evaluated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT (capability) DO UPDATE SET score = excluded.score, evaluated_with = excluded.evaluated_with,
           detail_json = excluded.detail_json, evaluated_at = excluded.evaluated_at`,
      )
      .run(
        capability,
        score,
        evaluatedWith,
        detail === undefined ? null : JSON.stringify(detail),
        nowIso(),
      );
  }
}

/** 事务 ↔ 目标关联。 */
export class MatterGoalRepo {
  constructor(private readonly db: Db) {}

  link(matterId: string, goalIds: readonly string[]): void {
    const stmt = this.db.prepare(
      'INSERT OR IGNORE INTO matter_goal (matter_id, goal_id) VALUES (?, ?)',
    );
    this.db.transaction(() => {
      for (const g of goalIds) stmt.run(matterId, g);
    })();
  }

  goalsOf(matterId: string): string[] {
    return this.db
      .prepare<[string], { goal_id: string }>('SELECT goal_id FROM matter_goal WHERE matter_id = ?')
      .all(matterId)
      .map((r) => r.goal_id);
  }

  /** 每个目标关联的进行中 / 已完成事务数（近 30 天）。 */
  counts(householdId: string): Map<string, { open: number; done: number }> {
    const since = new Date(Date.now() - 30 * 86_400_000).toISOString();
    const rows = this.db
      .prepare<[string, string], { goal_id: string; status: string; n: number }>(
        `SELECT mg.goal_id, m.status, COUNT(*) AS n FROM matter_goal mg JOIN matter m ON m.id = mg.matter_id
         WHERE m.household_id = ? AND m.updated_at >= ? GROUP BY mg.goal_id, m.status`,
      )
      .all(householdId, since);
    const out = new Map<string, { open: number; done: number }>();
    for (const r of rows) {
      const c = out.get(r.goal_id) ?? { open: 0, done: 0 };
      if (r.status === 'open') c.open += r.n;
      else if (r.status === 'done') c.done += r.n;
      out.set(r.goal_id, c);
    }
    return out;
  }
}

/** 家庭档案（入职时填写）。 */
export class ProfileRepo {
  constructor(private readonly db: Db) {}

  all(householdId: string): Array<{ category: string; key: string; value: string }> {
    return this.db
      .prepare<
        [string],
        { category: string; key: string; value: string }
      >('SELECT category, key, value FROM profile_fact WHERE household_id = ? ORDER BY category, key')
      .all(householdId);
  }

  set(householdId: string, facts: Array<{ category: string; key: string; value: string }>): void {
    const upsert = this.db.prepare(
      `INSERT INTO profile_fact (household_id, category, key, value, updated_at) VALUES (?, ?, ?, ?, ?)
       ON CONFLICT (household_id, category, key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at`,
    );
    const remove = this.db.prepare(
      'DELETE FROM profile_fact WHERE household_id = ? AND category = ? AND key = ?',
    );
    const now = nowIso();
    this.db.transaction(() => {
      for (const f of facts) {
        if (f.value.trim() === '') remove.run(householdId, f.category, f.key);
        else upsert.run(householdId, f.category, f.key, f.value.trim(), now);
      }
    })();
  }
}

export type OnboardingStep = 'profile' | 'goals' | 'permissions' | 'done';

export class OnboardingRepo {
  constructor(private readonly db: Db) {}

  get(householdId: string): { step: OnboardingStep; completedAt: string | null } {
    const row = this.db
      .prepare<
        [string],
        { step: OnboardingStep; completed_at: string | null }
      >('SELECT step, completed_at FROM onboarding WHERE household_id = ?')
      .get(householdId);
    return row
      ? { step: row.step, completedAt: row.completed_at }
      : { step: 'profile', completedAt: null };
  }

  set(householdId: string, step: OnboardingStep): void {
    const now = nowIso();
    this.db
      .prepare(
        `INSERT INTO onboarding (household_id, step, completed_at, updated_at) VALUES (?, ?, ?, ?)
         ON CONFLICT (household_id) DO UPDATE SET step = excluded.step, completed_at = excluded.completed_at, updated_at = excluded.updated_at`,
      )
      .run(householdId, step, step === 'done' ? now : null, now);
  }
}
