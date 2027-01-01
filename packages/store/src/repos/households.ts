import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';

export interface Household {
  id: string;
  name: string;
  timezone: string;
}

export type MemberRole = 'admin' | 'adult' | 'teen' | 'child' | 'elder';

export interface Member {
  id: string;
  householdId: string;
  name: string;
  role: MemberRole;
}

interface MemberRow {
  id: string;
  household_id: string;
  name: string;
  role: MemberRole;
}

const toMember = (r: MemberRow): Member => ({
  id: r.id,
  householdId: r.household_id,
  name: r.name,
  role: r.role,
});

export class HouseholdRepo {
  constructor(private readonly db: Db) {}

  /** P0 为单家庭部署：返回唯一的家庭，不存在时返回 undefined。 */
  getPrimary(): Household | undefined {
    return this.db
      .prepare<
        [],
        Household
      >('SELECT id, name, timezone FROM household ORDER BY created_at LIMIT 1')
      .get();
  }

  /** 初始化家庭与管理员成员（幂等：已存在时直接返回）。 */
  ensure(input: { name: string; timezone: string; ownerName: string }): {
    household: Household;
    owner: Member;
  } {
    return this.db.transaction(() => {
      const existing = this.getPrimary();
      if (existing) {
        const owner = this.db
          .prepare<
            [string],
            MemberRow
          >("SELECT id, household_id, name, role FROM member WHERE household_id = ? AND role = 'admin' ORDER BY created_at LIMIT 1")
          .get(existing.id);
        if (owner) return { household: existing, owner: toMember(owner) };
      }
      const now = nowIso();
      const household: Household = existing ?? {
        id: newId('hh'),
        name: input.name,
        timezone: input.timezone,
      };
      if (!existing) {
        this.db
          .prepare('INSERT INTO household (id, name, timezone, created_at) VALUES (?, ?, ?, ?)')
          .run(household.id, household.name, household.timezone, now);
      }
      const owner: Member = {
        id: newId('mbr'),
        householdId: household.id,
        name: input.ownerName,
        role: 'admin',
      };
      this.db
        .prepare(
          'INSERT INTO member (id, household_id, name, role, created_at) VALUES (?, ?, ?, ?, ?)',
        )
        .run(owner.id, owner.householdId, owner.name, owner.role, now);
      return { household, owner };
    })();
  }

  getMember(id: string): Member | undefined {
    const row = this.db
      .prepare<[string], MemberRow>('SELECT id, household_id, name, role FROM member WHERE id = ?')
      .get(id);
    return row ? toMember(row) : undefined;
  }

  listMembers(householdId: string): Member[] {
    return this.db
      .prepare<
        [string],
        MemberRow
      >('SELECT id, household_id, name, role FROM member WHERE household_id = ? ORDER BY created_at')
      .all(householdId)
      .map(toMember);
  }
}
