import { createHash, randomBytes } from 'node:crypto';
import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { MemberRole } from './households.js';
import type { Scope } from './memories.js';

/*
 * M1 日常能力的存储（docs/CAPABILITY_GAPS.md）：预算、日历镜像、成员邀请、导入记账。
 */

// ===========================================================================
// 预算
// ===========================================================================

export interface Budget {
  category: string;
  monthlyAmount: number;
  updatedAt: string;
}

/** 总预算的类别名。 */
export const TOTAL_BUDGET = '*';

export class BudgetRepo {
  constructor(private readonly db: Db) {}

  list(scope: Scope): Budget[] {
    return this.db
      .prepare<[string, string], { category: string; monthly_amount: number; updated_at: string }>(
        'SELECT category, monthly_amount, updated_at FROM budget WHERE household_id = ? AND owner_member_id = ? ORDER BY category',
      )
      .all(scope.householdId, scope.memberId)
      .map((r) => ({
        category: r.category,
        monthlyAmount: r.monthly_amount,
        updatedAt: r.updated_at,
      }));
  }

  set(scope: Scope, category: string, monthlyAmount: number): void {
    this.db
      .prepare(
        `INSERT INTO budget (household_id, owner_member_id, category, monthly_amount, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT (household_id, owner_member_id, category) DO UPDATE SET monthly_amount = excluded.monthly_amount, updated_at = excluded.updated_at`,
      )
      .run(scope.householdId, scope.memberId, category, monthlyAmount, nowIso());
  }

  remove(scope: Scope, category: string): boolean {
    return (
      this.db
        .prepare(
          'DELETE FROM budget WHERE household_id = ? AND owner_member_id = ? AND category = ?',
        )
        .run(scope.householdId, scope.memberId, category).changes > 0
    );
  }
}

// ===========================================================================
// 日历镜像
// ===========================================================================

export interface CalendarEvent {
  eventId: string;
  title: string;
  location: string | null;
  startAt: string;
  endAt: string;
  allDay: boolean;
}

export class CalendarRepo {
  constructor(private readonly db: Db) {}

  /**
   * 用手机上报的窗口替换镜像：窗口内没出现的事件视为已删除。
   * 手机只上报未来一段时间（例如 30 天）的事件，窗口之外的旧数据不动。
   */
  replaceWindow(
    scope: Scope,
    from: Date,
    to: Date,
    events: CalendarEvent[],
  ): { upserted: number; removed: number } {
    return this.db.transaction(() => {
      const now = nowIso();
      const removed = this.db
        .prepare(
          'DELETE FROM calendar_event WHERE household_id = ? AND owner_member_id = ? AND start_at >= ? AND start_at < ?',
        )
        .run(scope.householdId, scope.memberId, from.toISOString(), to.toISOString()).changes;
      const insert = this.db.prepare(
        `INSERT OR REPLACE INTO calendar_event (household_id, owner_member_id, event_id, title, location, start_at, end_at, all_day, synced_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      );
      for (const e of events) {
        insert.run(
          scope.householdId,
          scope.memberId,
          e.eventId,
          e.title.slice(0, 200),
          e.location?.slice(0, 200) ?? null,
          e.startAt,
          e.endAt,
          e.allDay ? 1 : 0,
          now,
        );
      }
      return { upserted: events.length, removed: Math.max(0, removed - events.length) };
    })();
  }

  list(scope: Scope, from: Date, to: Date): CalendarEvent[] {
    return this.db
      .prepare<
        [string, string, string, string],
        {
          event_id: string;
          title: string;
          location: string | null;
          start_at: string;
          end_at: string;
          all_day: number;
        }
      >(
        `SELECT event_id, title, location, start_at, end_at, all_day FROM calendar_event
         WHERE household_id = ? AND owner_member_id = ? AND start_at < ? AND end_at > ? ORDER BY start_at`,
      )
      .all(scope.householdId, scope.memberId, to.toISOString(), from.toISOString())
      .map((r) => ({
        eventId: r.event_id,
        title: r.title,
        location: r.location,
        startAt: r.start_at,
        endAt: r.end_at,
        allDay: r.all_day === 1,
      }));
  }
}

// ===========================================================================
// 成员与邀请
// ===========================================================================

const hash = (code: string) => createHash('sha256').update(code).digest('hex');

export class MemberRepo {
  constructor(private readonly db: Db) {}

  add(
    householdId: string,
    input: { name: string; role: Exclude<MemberRole, 'admin'> },
  ): { id: string } {
    const id = newId('mbr');
    this.db
      .prepare(
        'INSERT INTO member (id, household_id, name, role, created_at) VALUES (?, ?, ?, ?, ?)',
      )
      .run(id, householdId, input.name.trim().slice(0, 40), input.role, nowIso());
    return { id };
  }

  rename(householdId: string, memberId: string, name: string): boolean {
    return (
      this.db
        .prepare('UPDATE member SET name = ? WHERE id = ? AND household_id = ?')
        .run(name.trim().slice(0, 40), memberId, householdId).changes > 0
    );
  }

  /** 生成一次性邀请码（6 位数字 + 分隔，便于口头转告），默认 24 小时有效。只返回这一次。 */
  invite(
    householdId: string,
    memberId: string,
    ttlMs = 24 * 3_600_000,
  ): { code: string; expiresAt: string } {
    const digits = (randomBytes(4).readUInt32BE(0) % 1_000_000).toString().padStart(6, '0');
    const code = `${digits.slice(0, 3)}-${digits.slice(3)}-${randomBytes(3).toString('hex')}`;
    const expiresAt = new Date(Date.now() + ttlMs).toISOString();
    this.db
      .prepare(
        'INSERT INTO member_invite (code_hash, household_id, member_id, created_at, expires_at) VALUES (?, ?, ?, ?, ?)',
      )
      .run(hash(code), householdId, memberId, nowIso(), expiresAt);
    return { code, expiresAt };
  }

  /** 兑换邀请码：成功时返回成员（原子地标记已使用）。 */
  redeem(code: string): { householdId: string; memberId: string } | undefined {
    return this.db.transaction(() => {
      const row = this.db
        .prepare<
          [string, string],
          { household_id: string; member_id: string }
        >('SELECT household_id, member_id FROM member_invite WHERE code_hash = ? AND used_at IS NULL AND expires_at > ?')
        .get(hash(code.trim().toLowerCase()), nowIso());
      if (!row) return undefined;
      this.db
        .prepare('UPDATE member_invite SET used_at = ? WHERE code_hash = ?')
        .run(nowIso(), hash(code.trim().toLowerCase()));
      return { householdId: row.household_id, memberId: row.member_id };
    })();
  }
}
