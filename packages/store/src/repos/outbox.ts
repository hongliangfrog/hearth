import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import { storeEvents } from '../events.js';
import type { Scope } from './memories.js';

/** 要推给手机的一条通知。ref 让手机知道点按后打开哪里、按钮操作哪个对象。 */
export interface OutboxItem {
  id: string;
  title: string;
  body: string;
  priority: number;
  ref: {
    nudgeId?: string;
    reminderId?: string;
    matterId?: string;
    taskId?: string;
    /** 主动发现：手机通知上的按钮据此调用 /insights/:id/act 与 /feedback */
    insightId?: string;
    /** 该发现的建议动作文字（最多 2 个，顺序即 act 的下标） */
    insightActions?: string[];
    /** 等你决定的决策说明 */
    decisionId?: string;
    /** 放手档位的升档提议：值为类别，手机上的“好”据此调用 /autonomy/upgrade（需求 12.3） */
    autonomyUpgrade?: string;
    /** 等你决定（需求 11.4）：待确认操作编号，手机按钮据此调用 /confirmations/:id */
    pendingId?: string;
    /** 待确认操作的预览（通知正文之外的补充说明） */
    preview?: string;
    /** 决定题的选项：顺序即手机上按钮的顺序（最多 3 个） */
    options?: string[];
  };
  createdAt: string;
}

interface Row {
  id: string;
  title: string;
  body: string;
  priority: number;
  ref_json: string;
  created_at: string;
}

/**
 * 手机通知收件箱：服务端写入，手机按游标拉取（since = 上次拿到的最后一条的 createdAt）。
 * 手机可能多台：不做“已读即删”，而是保留到过期（默认 3 天），每台手机各自记住游标。
 */
export class OutboxRepo {
  constructor(private readonly db: Db) {}

  push(
    scope: Scope,
    item: { title: string; body: string; priority?: number; ref?: OutboxItem['ref'] },
    ttlMs = 3 * 86_400_000,
  ): string {
    const id = newId('obx');
    const now = new Date();
    this.db
      .prepare(
        `INSERT INTO device_outbox (id, household_id, member_id, title, body, priority, ref_json, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        item.title.slice(0, 200),
        item.body.slice(0, 2000),
        item.priority ?? 3,
        JSON.stringify(item.ref ?? {}),
        now.toISOString(),
        new Date(now.getTime() + ttlMs).toISOString(),
      );
    storeEvents.publish({
      type: 'outbox',
      householdId: scope.householdId,
      memberId: scope.memberId,
    });
    return id;
  }

  /** since 之后的通知（不含 since），按时间正序。 */
  since(scope: Scope, since: string | undefined, limit = 50): OutboxItem[] {
    const cutoff = since ?? new Date(Date.now() - 86_400_000).toISOString();
    return this.db
      .prepare<[string, string, string, string, number], Row>(
        `SELECT id, title, body, priority, ref_json, created_at FROM device_outbox
         WHERE household_id = ? AND member_id = ? AND created_at > ? AND expires_at > ?
         ORDER BY created_at ASC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, cutoff, nowIso(), limit)
      .map((r) => ({
        id: r.id,
        title: r.title,
        body: r.body,
        priority: r.priority,
        ref: JSON.parse(r.ref_json) as OutboxItem['ref'],
        createdAt: r.created_at,
      }));
  }

  purgeExpired(): number {
    return this.db.prepare('DELETE FROM device_outbox WHERE expires_at <= ?').run(nowIso()).changes;
  }
}
