import { newId, nowIso } from '@hearth/core';
import type { Repeat } from '@hearth/core';
import type { Db } from '../db.js';
import { storeEvents } from '../events.js';
import type { Scope } from './memories.js';

export type ReminderStatus = 'active' | 'done' | 'cancelled';

/** 通知该成员的手机：提醒有变化，立刻同步并重设本机闹钟（否则要等 15 分钟轮询）。 */
const changed = (scope: Scope) =>
  storeEvents.publish({
    type: 'reminders',
    householdId: scope.householdId,
    memberId: scope.memberId,
  });

export interface Reminder {
  id: string;
  ownerMemberId: string;
  title: string;
  note: string | null;
  dueAt: string;
  repeat: Repeat;
  status: ReminderStatus;
  notifiedAt: string | null;
  createdAt: string;
  updatedAt: string;
}

interface ReminderRow {
  id: string;
  household_id: string;
  owner_member_id: string;
  title: string;
  note: string | null;
  due_at: string;
  repeat: Repeat;
  status: ReminderStatus;
  notified_at: string | null;
  created_at: string;
  updated_at: string;
}

const toReminder = (r: ReminderRow): Reminder => ({
  id: r.id,
  ownerMemberId: r.owner_member_id,
  title: r.title,
  note: r.note,
  dueAt: r.due_at,
  repeat: r.repeat,
  status: r.status,
  notifiedAt: r.notified_at,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

const COLUMNS =
  'id, household_id, owner_member_id, title, note, due_at, repeat, status, notified_at, created_at, updated_at';

export interface DueReminder extends Reminder {
  householdId: string;
}

export class ReminderRepo {
  constructor(private readonly db: Db) {}

  create(
    scope: Scope,
    input: { title: string; dueAt: Date; repeat: Repeat; note?: string },
  ): Reminder {
    const now = nowIso();
    const row: ReminderRow = {
      id: newId('rem'),
      household_id: scope.householdId,
      owner_member_id: scope.memberId,
      title: input.title.trim(),
      note: input.note?.trim() || null,
      due_at: input.dueAt.toISOString(),
      repeat: input.repeat,
      status: 'active',
      notified_at: null,
      created_at: now,
      updated_at: now,
    };
    this.db
      .prepare(
        `INSERT INTO reminder (${COLUMNS}) VALUES (@id, @household_id, @owner_member_id, @title, @note, @due_at, @repeat, @status, @notified_at, @created_at, @updated_at)`,
      )
      .run(row);
    changed(scope);
    return toReminder(row);
  }

  get(scope: Scope, id: string): Reminder | undefined {
    const row = this.db
      .prepare<
        [string, string, string],
        ReminderRow
      >(`SELECT ${COLUMNS} FROM reminder WHERE id = ? AND household_id = ? AND owner_member_id = ?`)
      .get(id, scope.householdId, scope.memberId);
    return row ? toReminder(row) : undefined;
  }

  list(
    scope: Scope,
    filter: { status?: ReminderStatus | 'all'; from?: Date; to?: Date; limit?: number } = {},
  ): Reminder[] {
    const where = ['household_id = @householdId', 'owner_member_id = @memberId'];
    const params: Record<string, unknown> = { ...scope, limit: filter.limit ?? 50 };
    const status = filter.status ?? 'active';
    if (status !== 'all') {
      where.push('status = @status');
      params['status'] = status;
    }
    if (filter.from) {
      where.push('due_at >= @from');
      params['from'] = filter.from.toISOString();
    }
    if (filter.to) {
      where.push('due_at < @to');
      params['to'] = filter.to.toISOString();
    }
    return this.db
      .prepare<Record<string, unknown>, ReminderRow>(
        `SELECT ${COLUMNS} FROM reminder WHERE ${where.join(' AND ')} ORDER BY due_at LIMIT @limit`,
      )
      .all(params)
      .map(toReminder);
  }

  /** 自某时刻起有变化的提醒（手机离线缓存增量同步，docs/shengji/UPGRADE_REQUIREMENTS.md D-6）。 */
  updatedSince(scope: Scope, since: string, limit = 500): Reminder[] {
    return this.db
      .prepare<[string, string, string, number], ReminderRow>(
        `SELECT ${COLUMNS} FROM reminder
         WHERE household_id = ? AND owner_member_id = ? AND updated_at > ?
         ORDER BY due_at LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, since, limit)
      .map(toReminder);
  }

  update(
    scope: Scope,
    id: string,
    patch: {
      title?: string;
      note?: string | null;
      dueAt?: Date;
      repeat?: Repeat;
      status?: ReminderStatus;
    },
  ): Reminder | undefined {
    const current = this.get(scope, id);
    if (!current) return undefined;
    const dueChanged = patch.dueAt !== undefined && patch.dueAt.toISOString() !== current.dueAt;
    const next: ReminderRow = {
      id,
      household_id: scope.householdId,
      owner_member_id: scope.memberId,
      title: patch.title?.trim() ?? current.title,
      note: patch.note === undefined ? current.note : patch.note?.trim() || null,
      due_at: patch.dueAt?.toISOString() ?? current.dueAt,
      repeat: patch.repeat ?? current.repeat,
      status: patch.status ?? current.status,
      // 改了时间就重新提醒
      notified_at: dueChanged ? null : current.notifiedAt,
      created_at: current.createdAt,
      updated_at: nowIso(),
    };
    const { created_at: _createdAt, ...updateParams } = next;
    this.db
      .prepare(
        `UPDATE reminder SET title=@title, note=@note, due_at=@due_at, repeat=@repeat, status=@status, notified_at=@notified_at, updated_at=@updated_at
         WHERE id=@id AND household_id=@household_id AND owner_member_id=@owner_member_id`,
      )
      .run(updateParams);
    changed(scope);
    return toReminder(next);
  }

  delete(scope: Scope, id: string): boolean {
    const r = this.db
      .prepare('DELETE FROM reminder WHERE id = ? AND household_id = ? AND owner_member_id = ?')
      .run(id, scope.householdId, scope.memberId);
    if (r.changes > 0) changed(scope);
    return r.changes > 0;
  }

  /** 调度器使用：已到期、尚未通知的提醒（跨成员）。 */
  listDue(now: Date, limit = 100): DueReminder[] {
    return this.db
      .prepare<[string, number], ReminderRow>(
        `SELECT ${COLUMNS} FROM reminder WHERE status = 'active' AND notified_at IS NULL AND due_at <= ? ORDER BY due_at LIMIT ?`,
      )
      .all(now.toISOString(), limit)
      .map((r) => ({ ...toReminder(r), householdId: r.household_id }));
  }

  /**
   * 调度器使用：标记已通知；重复提醒推进到下一次并清除通知标记。
   *
   * 推了时刻就必须发一次 `reminders` 事件：镜像清单的去重键是 `rem:<id>:<dueAt 毫秒>`，
   * 时刻一变键就变，手机不重拉一次就会按上一次的点排闹钟（R06 M0 / A-P0-6 时序）。
   * 只标已通知（next 为空）时 due_at 没动，不发事件，免得手机白跑一趟。
   */
  markNotified(scope: Scope, id: string, next: { dueAt: Date } | null): void {
    const now = nowIso();
    if (next) {
      this.db
        .prepare('UPDATE reminder SET due_at = ?, notified_at = NULL, updated_at = ? WHERE id = ?')
        .run(next.dueAt.toISOString(), now, id);
      changed(scope);
    } else {
      this.db
        .prepare('UPDATE reminder SET notified_at = ?, updated_at = ? WHERE id = ?')
        .run(now, now, id);
    }
  }
}
