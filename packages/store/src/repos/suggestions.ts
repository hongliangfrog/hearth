import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

export type SuggestionChannel = 'push' | 'today' | 'brief' | 'hold';
export type SuggestionStatus = 'pending' | 'shown' | 'acted' | 'dismissed' | 'muted' | 'expired';

export interface Suggestion {
  id: string;
  origin: string;
  originId: string | null;
  category: string;
  fingerprint: string;
  title: string;
  payload: Record<string, unknown>;
  loss: number;
  dueAt: string | null;
  confidence: number;
  interrupt: number;
  mustPush: boolean;
  score: number;
  channel: SuggestionChannel;
  status: SuggestionStatus;
  feedback: string | null;
  createdAt: string;
  shownAt: string | null;
  actedAt: string | null;
}

interface Row {
  id: string;
  origin: string;
  origin_id: string | null;
  category: string;
  fingerprint: string;
  title: string;
  payload_json: string;
  loss: number;
  due_at: string | null;
  confidence: number;
  interrupt: number;
  must_push: number;
  score: number;
  channel: SuggestionChannel;
  status: SuggestionStatus;
  feedback: string | null;
  created_at: string;
  shown_at: string | null;
  acted_at: string | null;
}

const COLS =
  'id, origin, origin_id, category, fingerprint, title, payload_json, loss, due_at, confidence, interrupt, must_push, score, channel, status, feedback, created_at, shown_at, acted_at';

const toSuggestion = (r: Row): Suggestion => ({
  id: r.id,
  origin: r.origin,
  originId: r.origin_id,
  category: r.category,
  fingerprint: r.fingerprint,
  title: r.title,
  payload: JSON.parse(r.payload_json) as Record<string, unknown>,
  loss: r.loss,
  dueAt: r.due_at,
  confidence: r.confidence,
  interrupt: r.interrupt,
  mustPush: r.must_push === 1,
  score: r.score,
  channel: r.channel,
  status: r.status,
  feedback: r.feedback,
  createdAt: r.created_at,
  shownAt: r.shown_at,
  actedAt: r.acted_at,
});

export interface SuggestionWrite {
  origin: string;
  originId?: string | null;
  category?: string;
  fingerprint: string;
  title: string;
  payload?: Record<string, unknown>;
  loss: number;
  dueAt?: string | null;
  confidence?: number;
  interrupt?: number;
  mustPush?: boolean;
}

/** 统一候选池存储（EVOLUTION_DESIGN §2.4）。排序与分配在 gateway/src/rank。 */
export class SuggestionRepo {
  constructor(private readonly db: Db) {}

  get(scope: Scope, id: string): Suggestion | undefined {
    const row = this.db
      .prepare<[string, string, string], Row>(
        `SELECT ${COLS} FROM suggestion WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .get(id, scope.householdId, scope.memberId);
    return row ? toSuggestion(row) : undefined;
  }

  /** 同一件事（指纹）仍在池里的那条。 */
  findLive(scope: Scope, fingerprint: string): Suggestion | undefined {
    const row = this.db
      .prepare<[string, string, string], Row>(
        `SELECT ${COLS} FROM suggestion WHERE household_id = ? AND member_id = ? AND fingerprint = ?
         AND status IN ('pending','shown')`,
      )
      .get(scope.householdId, scope.memberId, fingerprint);
    return row ? toSuggestion(row) : undefined;
  }

  /** 新增；同指纹仍在池里就更新其内容（不重复入池）。 */
  upsert(scope: Scope, w: SuggestionWrite): { suggestion: Suggestion; created: boolean } {
    const live = this.findLive(scope, w.fingerprint);
    if (live) {
      this.db
        .prepare(
          `UPDATE suggestion SET title = ?, payload_json = ?, loss = ?, due_at = ?, confidence = ?, interrupt = ?, must_push = ?
           WHERE id = ?`,
        )
        .run(
          w.title,
          JSON.stringify(w.payload ?? live.payload),
          w.loss,
          w.dueAt ?? live.dueAt,
          w.confidence ?? live.confidence,
          w.interrupt ?? live.interrupt,
          w.mustPush ? 1 : live.mustPush ? 1 : 0,
          live.id,
        );
      const updated = this.get(scope, live.id);
      if (!updated) throw new Error('suggestion 更新后读回失败');
      return { suggestion: updated, created: false };
    }
    const id = newId('sug');
    this.db
      .prepare(
        `INSERT INTO suggestion (id, household_id, member_id, origin, origin_id, category, fingerprint, title,
           payload_json, loss, due_at, confidence, interrupt, must_push, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        w.origin,
        w.originId ?? null,
        w.category ?? 'general',
        w.fingerprint,
        w.title,
        JSON.stringify(w.payload ?? {}),
        w.loss,
        w.dueAt ?? null,
        w.confidence ?? 0.7,
        w.interrupt ?? 2,
        w.mustPush ? 1 : 0,
        nowIso(),
      );
    const created = this.get(scope, id);
    if (!created) throw new Error('suggestion 写入后读回失败');
    return { suggestion: created, created: true };
  }

  /** 排序器写回分数与渠道。 */
  setRank(id: string, score: number, channel: SuggestionChannel): void {
    this.db.prepare('UPDATE suggestion SET score = ?, channel = ? WHERE id = ?').run(score, channel, id);
  }

  setStatus(scope: Scope, id: string, status: SuggestionStatus, feedback?: string): boolean {
    const now = nowIso();
    const r = this.db
      .prepare(
        `UPDATE suggestion SET status = ?, feedback = COALESCE(?, feedback),
           shown_at = CASE WHEN ? = 'shown' THEN COALESCE(shown_at, ?) ELSE shown_at END,
           acted_at = CASE WHEN ? = 'acted' THEN ? ELSE acted_at END
         WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .run(status, feedback ?? null, status, now, status, now, id, scope.householdId, scope.memberId);
    return r.changes > 0;
  }

  /** 仍在池里的（待分配 / 展示中）。 */
  live(scope: Scope, limit = 200): Suggestion[] {
    return this.db
      .prepare<[string, string, number], Row>(
        `SELECT ${COLS} FROM suggestion WHERE household_id = ? AND member_id = ? AND status IN ('pending','shown')
         ORDER BY score DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, limit)
      .map(toSuggestion);
  }

  byChannel(scope: Scope, channel: SuggestionChannel, limit: number): Suggestion[] {
    return this.db
      .prepare<[string, string, string, number], Row>(
        `SELECT ${COLS} FROM suggestion WHERE household_id = ? AND member_id = ? AND channel = ?
         AND status IN ('pending','shown') ORDER BY score DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, channel, limit)
      .map(toSuggestion);
  }

  /** 今天已推送的条数（推送预算）。 */
  pushedSince(scope: Scope, sinceIso: string): number {
    return (
      this.db
        .prepare<[string, string, string], { n: number }>(
          `SELECT COUNT(*) AS n FROM suggestion WHERE household_id = ? AND member_id = ? AND channel = 'push'
           AND shown_at IS NOT NULL AND shown_at >= ?`,
        )
        .get(scope.householdId, scope.memberId, sinceIso)?.n ?? 0
    );
  }

  expireOld(beforeIso: string): number {
    return this.db
      .prepare(`UPDATE suggestion SET status = 'expired' WHERE status IN ('pending','shown') AND created_at < ? AND due_at IS NULL`)
      .run(beforeIso).changes;
  }

  // ---- 权重 ----
  weight(scope: Scope, origin: string, category: string): number {
    return (
      this.db
        .prepare<[string, string, string, string], { weight: number }>(
          'SELECT weight FROM suggestion_weight WHERE household_id = ? AND member_id = ? AND origin = ? AND category = ?',
        )
        .get(scope.householdId, scope.memberId, origin, category)?.weight ?? 1
    );
  }

  setWeight(scope: Scope, origin: string, category: string, weight: number): void {
    const w = Math.min(2, Math.max(0.2, weight));
    this.db
      .prepare(
        `INSERT INTO suggestion_weight (household_id, member_id, origin, category, weight, updated_at)
         VALUES (?, ?, ?, ?, ?, ?)
         ON CONFLICT (household_id, member_id, origin, category) DO UPDATE SET weight = excluded.weight, updated_at = excluded.updated_at`,
      )
      .run(scope.householdId, scope.memberId, origin, category, w, nowIso());
  }
}
