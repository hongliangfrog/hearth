import { newId, nowIso } from '@hearth/core';
import type { Card, CardInput, CardStatus } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/** 卡片表的一行。payload_json 存净化后的引擎字段，其余是服务端补的身份与状态。 */
interface Row {
  id: string;
  household_id: string;
  member_id: string;
  topic: string;
  surface: 'today' | 'chat' | 'notify';
  payload_json: string;
  priority: number;
  status: CardStatus;
  result: string | null;
  source_engine: string | null;
  conversation_id: string | null;
  created_at: string;
  updated_at: string;
  expires_at: string | null;
}

/**
 * 把一行还原成对外的 Card：payload_json 里是引擎字段（topic/tag/tone/headline/…），
 * id/createdAt/status/result/v 由服务端在写入时补。payload 一定是 CardService 校验后写进去的合法 JSON。
 */
const toCard = (r: Row): Card => {
  const payload = JSON.parse(r.payload_json) as CardInput;
  return {
    ...payload,
    v: 1,
    id: r.id,
    createdAt: r.created_at,
    status: r.status,
    priority: r.priority,
    ...(r.result !== null ? { result: r.result } : {}),
  };
};

const COLS =
  'id, household_id, member_id, topic, surface, payload_json, priority, status, result, ' +
  'source_engine, conversation_id, created_at, updated_at, expires_at';

/** 一张卡入库时的可给字段（id 与时间戳由本层生成）。 */
export interface CardCreateInput {
  topic: string;
  surface: 'today' | 'chat' | 'notify';
  payload: CardInput;
  priority: number;
  sourceEngine: string | null;
  conversationId: string | null;
  expiresAt: string | null;
}

/** 静默记录（card_mute 一行）。 */
export interface CardMute {
  mode: 'topic' | '24h' | 'until_change';
  untilAt: string | null;
  fingerprint: string | null;
}

/**
 * 卡片存储层（R06 M3 / SPEC §10.4）。所有查询都按 scope 过滤，绝不跨主人取卡。
 * 时间一律由调用方传入 Date 再 toISOString，与 routines.ts 同一写法。
 */
export class CardRepo {
  constructor(private readonly db: Db) {}

  create(scope: Scope, input: CardCreateInput): Card {
    const id = newId('crd');
    const at = nowIso();
    this.db
      .prepare(
        `INSERT INTO card (id, household_id, member_id, topic, surface, payload_json, priority,
           status, source_engine, conversation_id, created_at, updated_at, expires_at)
         VALUES (@id, @household_id, @member_id, @topic, @surface, @payload_json, @priority,
           'active', @source_engine, @conversation_id, @created_at, @updated_at, @expires_at)`,
      )
      .run({
        id,
        household_id: scope.householdId,
        member_id: scope.memberId,
        topic: input.topic,
        surface: input.surface,
        payload_json: JSON.stringify(input.payload),
        priority: input.priority,
        source_engine: input.sourceEngine,
        conversation_id: input.conversationId,
        created_at: at,
        updated_at: at,
        expires_at: input.expiresAt,
      });
    const row = this.getRow(scope, id);
    if (!row) throw new Error('card insert failed');
    return toCard(row);
  }

  get(scope: Scope, id: string): Card | undefined {
    const row = this.getRow(scope, id);
    return row ? toCard(row) : undefined;
  }

  /** 某 surface 上仍有效（active 且未过期）的卡，按优先级、创建时间倒序。 */
  listActive(scope: Scope, surface: 'today' | 'chat' | 'notify', limit: number, now: Date): Card[] {
    return this.db
      .prepare<Record<string, unknown>, Row>(
        `SELECT ${COLS} FROM card
         WHERE household_id = @householdId AND member_id = @memberId AND surface = @surface
           AND status = 'active' AND (expires_at IS NULL OR expires_at > @now)
         ORDER BY priority DESC, created_at DESC LIMIT @limit`,
      )
      .all({ ...scope, surface, now: now.toISOString(), limit })
      .map(toCard);
  }

  /** 同 topic 在 sinceIso 之后最新的一张（任何状态，供 CardService 判断合并还是拒收）。 */
  latestByTopic(scope: Scope, topic: string, sinceIso: string): Card | undefined {
    const row = this.db
      .prepare<Record<string, unknown>, Row>(
        `SELECT ${COLS} FROM card
         WHERE household_id = @householdId AND member_id = @memberId AND topic = @topic
           AND created_at >= @since
         ORDER BY created_at DESC, rowid DESC LIMIT 1`,
      )
      .get({ ...scope, topic, since: sinceIso });
    return row ? toCard(row) : undefined;
  }

  /** 某会话里最新的一张卡（聊天出卡时按 conversationId 回取，不解析文字）。 */
  latestForConversation(scope: Scope, conversationId: string): Card | undefined {
    const row = this.db
      .prepare<Record<string, unknown>, Row>(
        `SELECT ${COLS} FROM card
         WHERE household_id = @householdId AND member_id = @memberId AND conversation_id = @cid
         ORDER BY created_at DESC, rowid DESC LIMIT 1`,
      )
      .get({ ...scope, cid: conversationId });
    return row ? toCard(row) : undefined;
  }

  /** 合并更新：换内容（payload）与优先级，其余列（id/created_at/status）不动。 */
  updatePayload(scope: Scope, id: string, payload: CardInput, priority: number): boolean {
    return (
      this.db
        .prepare(
          `UPDATE card SET payload_json = ?, priority = ?, updated_at = ?
           WHERE id = ? AND household_id = ? AND member_id = ?`,
        )
        .run(JSON.stringify(payload), priority, nowIso(), id, scope.householdId, scope.memberId)
        .changes > 0
    );
  }

  /** 改状态并回写结果文案；result 为 undefined 时保留原值（COALESCE）。 */
  setStatus(
    scope: Scope,
    id: string,
    status: 'done' | 'dismissed' | 'expired',
    result?: string,
  ): boolean {
    return (
      this.db
        .prepare(
          `UPDATE card SET status = ?, result = COALESCE(?, result), updated_at = ?
           WHERE id = ? AND household_id = ? AND member_id = ?`,
        )
        .run(status, result ?? null, nowIso(), id, scope.householdId, scope.memberId).changes > 0
    );
  }

  /** 到期批量置 expired（跨成员，由调度器调用）；返回处理条数。 */
  expireDue(now: Date): number {
    return this.db
      .prepare(
        `UPDATE card SET status = 'expired', updated_at = ?
         WHERE status = 'active' AND expires_at IS NOT NULL AND expires_at <= ?`,
      )
      .run(now.toISOString(), now.toISOString()).changes;
  }

  /** 写/覆盖静默记录：同一 (household, member, topic) 只留最新一条。 */
  mute(
    scope: Scope,
    topic: string,
    mode: 'topic' | '24h' | 'until_change',
    untilAt: string | null,
    fingerprint: string | null,
  ): void {
    this.db
      .prepare(
        `INSERT INTO card_mute (household_id, member_id, topic, mode, until_at, fingerprint, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(household_id, member_id, topic)
         DO UPDATE SET mode = excluded.mode, until_at = excluded.until_at,
           fingerprint = excluded.fingerprint, created_at = excluded.created_at`,
      )
      .run(
        scope.householdId,
        scope.memberId,
        topic,
        mode,
        untilAt,
        fingerprint,
        nowIso(),
      );
  }

  muteOf(scope: Scope, topic: string): CardMute | undefined {
    const r = this.db
      .prepare<
        [string, string, string],
        { mode: 'topic' | '24h' | 'until_change'; until_at: string | null; fingerprint: string | null }
      >(
        'SELECT mode, until_at, fingerprint FROM card_mute WHERE household_id = ? AND member_id = ? AND topic = ?',
      )
      .get(scope.householdId, scope.memberId, topic);
    return r
      ? { mode: r.mode, untilAt: r.until_at, fingerprint: r.fingerprint }
      : undefined;
  }

  private getRow(scope: Scope, id: string): Row | undefined {
    return this.db
      .prepare<[string, string, string], Row>(
        `SELECT ${COLS} FROM card WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .get(id, scope.householdId, scope.memberId);
  }
}
