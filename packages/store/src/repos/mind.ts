import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/*
 * 懂我的管家的数据层（迁移 v15）：幂等、用户模型、决策说明、主动发现、复盘、多图、轨迹、手机能力使用审计。
 * 只做读写，不含业务判断；业务在 @hearth/butler 与 @hearth/mcp-server。
 */

const parse = <T>(s: string | null | undefined, fallback: T): T => {
  if (!s) return fallback;
  try {
    return JSON.parse(s) as T;
  } catch {
    return fallback;
  }
};

// ===========================================================================
// 幂等
// ===========================================================================

export class IdempotencyRepo {
  constructor(private readonly db: Db) {}

  get(key: string): { tool: string; result: unknown } | undefined {
    const row = this.db
      .prepare<[string], { tool: string; result_json: string }>(
        'SELECT tool, result_json FROM idempotency WHERE key = ?',
      )
      .get(key);
    return row ? { tool: row.tool, result: parse(row.result_json, null) } : undefined;
  }

  /** 记录首次结果；已存在时不覆盖（并发重放时以先写入者为准）。 */
  put(householdId: string, key: string, tool: string, result: unknown): void {
    this.db
      .prepare(
        'INSERT OR IGNORE INTO idempotency (key, household_id, tool, result_json, created_at) VALUES (?, ?, ?, ?, ?)',
      )
      .run(key, householdId, tool, JSON.stringify(result ?? null), nowIso());
  }

  purgeOlderThan(days = 7, now = new Date()): number {
    const cutoff = new Date(now.getTime() - days * 86_400_000).toISOString();
    return this.db.prepare('DELETE FROM idempotency WHERE created_at < ?').run(cutoff).changes;
  }
}

// ===========================================================================
// 用户模型
// ===========================================================================

export type TraitKind = 'fact' | 'preference' | 'routine' | 'decision_style' | 'relation' | 'goal';
export type TraitStatus = 'confirmed' | 'inferred' | 'rejected';
export interface TraitEvidence {
  type: 'chat' | 'feedback' | 'behavior' | 'media' | 'signal' | 'decision' | 'owner';
  ref?: string;
  note?: string;
  at: string;
}
export interface UserTrait {
  id: string;
  memberId: string;
  kind: TraitKind;
  key: string;
  value: unknown;
  confidence: number;
  status: TraitStatus;
  evidence: TraitEvidence[];
  createdAt: string;
  updatedAt: string;
}

interface TraitRow {
  id: string;
  member_id: string;
  kind: TraitKind;
  key: string;
  value_json: string;
  confidence: number;
  status: TraitStatus;
  evidence_json: string;
  created_at: string;
  updated_at: string;
}

const toTrait = (r: TraitRow): UserTrait => ({
  id: r.id,
  memberId: r.member_id,
  kind: r.kind,
  key: r.key,
  value: parse(r.value_json, null),
  confidence: r.confidence,
  status: r.status,
  evidence: parse<TraitEvidence[]>(r.evidence_json, []),
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

const MAX_EVIDENCE = 20;

export class UserTraitRepo {
  constructor(private readonly db: Db) {}

  list(scope: Scope, filter: { status?: TraitStatus | 'active'; kind?: TraitKind } = {}): UserTrait[] {
    const where = ['household_id = @householdId', 'member_id = @memberId'];
    const params: Record<string, unknown> = { ...scope };
    if (filter.status === 'active') where.push("status != 'rejected'");
    else if (filter.status) {
      where.push('status = @status');
      params['status'] = filter.status;
    }
    if (filter.kind) {
      where.push('kind = @kind');
      params['kind'] = filter.kind;
    }
    return this.db
      .prepare<Record<string, unknown>, TraitRow>(
        `SELECT * FROM user_trait WHERE ${where.join(' AND ')} ORDER BY status = 'confirmed' DESC, confidence DESC, updated_at DESC`,
      )
      .all(params)
      .map(toTrait);
  }

  get(scope: Scope, id: string): UserTrait | undefined {
    const row = this.db
      .prepare<[string, string, string], TraitRow>(
        'SELECT * FROM user_trait WHERE id = ? AND household_id = ? AND member_id = ?',
      )
      .get(id, scope.householdId, scope.memberId);
    return row ? toTrait(row) : undefined;
  }

  find(scope: Scope, kind: TraitKind, key: string): UserTrait | undefined {
    const row = this.db
      .prepare<[string, string, string, string], TraitRow>(
        'SELECT * FROM user_trait WHERE household_id = ? AND member_id = ? AND kind = ? AND key = ?',
      )
      .get(scope.householdId, scope.memberId, kind, key);
    return row ? toTrait(row) : undefined;
  }

  /**
   * 写入或加强一项理解：
   * - 已被主人否认（rejected）的，只有 force 时才会被改写，否则只追加证据（下次推断时当负样本）；
   * - 已确认的，值不同则以新值为准仅当 status=confirmed（主人亲口说的）；
   * - 推断的，置信度取新旧较大值，证据合并（最多 20 条）。
   */
  upsert(
    scope: Scope,
    input: {
      kind: TraitKind;
      key: string;
      value: unknown;
      confidence: number;
      status?: TraitStatus;
      evidence?: TraitEvidence[];
      force?: boolean;
    },
  ): UserTrait {
    const now = nowIso();
    const existing = this.find(scope, input.kind, input.key);
    const confidence = Math.max(0, Math.min(1, input.confidence));
    if (!existing) {
      const t: UserTrait = {
        id: newId('trt'),
        memberId: scope.memberId,
        kind: input.kind,
        key: input.key,
        value: input.value,
        confidence,
        status: input.status ?? 'inferred',
        evidence: (input.evidence ?? []).slice(-MAX_EVIDENCE),
        createdAt: now,
        updatedAt: now,
      };
      this.db
        .prepare(
          `INSERT INTO user_trait (id, household_id, member_id, kind, key, value_json, confidence, status, evidence_json, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        )
        .run(
          t.id,
          scope.householdId,
          scope.memberId,
          t.kind,
          t.key,
          JSON.stringify(t.value),
          t.confidence,
          t.status,
          JSON.stringify(t.evidence),
          now,
          now,
        );
      return t;
    }
    const evidence = [...existing.evidence, ...(input.evidence ?? [])].slice(-MAX_EVIDENCE);
    let { value, status } = existing;
    let next = existing.confidence;
    if (existing.status === 'rejected' && !input.force) {
      // 被否认的只记证据
    } else if (input.status === 'confirmed' || input.force) {
      value = input.value;
      status = input.status ?? existing.status;
      next = Math.max(confidence, input.status === 'confirmed' ? 1 : confidence);
    } else if (existing.status === 'confirmed') {
      // 推断不覆盖主人确认过的值
    } else {
      const same = JSON.stringify(existing.value) === JSON.stringify(input.value);
      value = input.value;
      next = same ? Math.min(1, Math.max(existing.confidence, confidence) + 0.05) : confidence;
    }
    this.db
      .prepare(
        'UPDATE user_trait SET value_json = ?, confidence = ?, status = ?, evidence_json = ?, updated_at = ? WHERE id = ?',
      )
      .run(JSON.stringify(value), next, status, JSON.stringify(evidence), now, existing.id);
    return { ...existing, value, confidence: next, status, evidence, updatedAt: now };
  }

  setStatus(scope: Scope, id: string, status: TraitStatus, value?: unknown): UserTrait | undefined {
    const t = this.get(scope, id);
    if (!t) return undefined;
    const now = nowIso();
    const v = value === undefined ? t.value : value;
    this.db
      .prepare(
        'UPDATE user_trait SET status = ?, value_json = ?, confidence = ?, updated_at = ? WHERE id = ?',
      )
      .run(status, JSON.stringify(v), status === 'confirmed' ? 1 : t.confidence, now, id);
    return { ...t, status, value: v, confidence: status === 'confirmed' ? 1 : t.confidence, updatedAt: now };
  }
}

// ===========================================================================
// 决策说明
// ===========================================================================

export interface StoredMemo {
  id: string;
  matterId: string | null;
  conversationId: string | null;
  memo: unknown;
  chosenOption: string | null;
  chosenNote: string | null;
  chosenAt: string | null;
  createdAt: string;
}

export class DecisionMemoRepo {
  constructor(private readonly db: Db) {}

  create(
    scope: Scope,
    input: { matterId?: string | null; conversationId?: string | null; memo: unknown },
  ): StoredMemo {
    const m: StoredMemo = {
      id: newId('dmo'),
      matterId: input.matterId ?? null,
      conversationId: input.conversationId ?? null,
      memo: input.memo,
      chosenOption: null,
      chosenNote: null,
      chosenAt: null,
      createdAt: nowIso(),
    };
    this.db
      .prepare(
        `INSERT INTO decision_memo (id, household_id, member_id, matter_id, conversation_id, memo_json, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(m.id, scope.householdId, scope.memberId, m.matterId, m.conversationId, JSON.stringify(m.memo), m.createdAt);
    return m;
  }

  get(scope: Scope, id: string): StoredMemo | undefined {
    const r = this.db
      .prepare<
        [string, string, string],
        {
          id: string;
          matter_id: string | null;
          conversation_id: string | null;
          memo_json: string;
          chosen_option: string | null;
          chosen_note: string | null;
          chosen_at: string | null;
          created_at: string;
        }
      >('SELECT * FROM decision_memo WHERE id = ? AND household_id = ? AND member_id = ?')
      .get(id, scope.householdId, scope.memberId);
    return r
      ? {
          id: r.id,
          matterId: r.matter_id,
          conversationId: r.conversation_id,
          memo: parse(r.memo_json, null),
          chosenOption: r.chosen_option,
          chosenNote: r.chosen_note,
          chosenAt: r.chosen_at,
          createdAt: r.created_at,
        }
      : undefined;
  }

  recent(scope: Scope, limit = 20): StoredMemo[] {
    return this.db
      .prepare<[string, string, number], { id: string }>(
        'SELECT id FROM decision_memo WHERE household_id = ? AND member_id = ? ORDER BY created_at DESC LIMIT ?',
      )
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => this.get(scope, r.id))
      .filter((m): m is StoredMemo => m !== undefined);
  }

  /** 本会话最近 withinMs 内是否产出过决策说明（决策先于写入的门禁）。 */
  hasRecentInConversation(scope: Scope, conversationId: string, withinMs: number, now = new Date()): boolean {
    const since = new Date(now.getTime() - withinMs).toISOString();
    return (
      (this.db
        .prepare<[string, string, string, string], { n: number }>(
          'SELECT COUNT(*) AS n FROM decision_memo WHERE household_id = ? AND member_id = ? AND conversation_id = ? AND created_at >= ?',
        )
        .get(scope.householdId, scope.memberId, conversationId, since)?.n ?? 0) > 0
    );
  }

  choose(scope: Scope, id: string, option: string, note?: string): StoredMemo | undefined {
    const r = this.db
      .prepare(
        'UPDATE decision_memo SET chosen_option = ?, chosen_note = ?, chosen_at = ? WHERE id = ? AND household_id = ? AND member_id = ? AND chosen_option IS NULL',
      )
      .run(option, note ?? null, nowIso(), id, scope.householdId, scope.memberId);
    return r.changes > 0 ? this.get(scope, id) : undefined;
  }
  // ---- E5：决策卡 v2（迁移 v28 的列）----
  /** 把一条备忘标为 v2，并记领域与截止。 */
  markV2(id: string, x: { domain: string; deadlineAt?: string | null }): void {
    this.db
      .prepare('UPDATE decision_memo SET schema_version = 2, domain = ?, deadline_at = ? WHERE id = ?')
      .run(x.domain, x.deadlineAt ?? null, id);
  }
  /** 选定后设定回看时间。 */
  setFollowup(scope: Scope, id: string, followupAt: string): void {
    this.db
      .prepare('UPDATE decision_memo SET followup_at = ? WHERE id = ? AND household_id = ? AND member_id = ?')
      .run(followupAt, id, scope.householdId, scope.memberId);
  }
  /** 主人回填结果。 */
  setOutcome(scope: Scope, id: string, outcome: unknown): boolean {
    return (
      this.db
        .prepare('UPDATE decision_memo SET outcome_json = ? WHERE id = ? AND household_id = ? AND member_id = ?')
        .run(JSON.stringify(outcome), id, scope.householdId, scope.memberId).changes > 0
    );
  }
  setReview(scope: Scope, id: string, review: unknown): boolean {
    return (
      this.db
        .prepare(
          'UPDATE decision_memo SET review_json = ?, reviewed_at = ? WHERE id = ? AND household_id = ? AND member_id = ?',
        )
        .run(JSON.stringify(review), nowIso(), id, scope.householdId, scope.memberId).changes > 0
    );
  }
  /** v2 扩展列（档案、跟进用）。 */
  meta(
    scope: Scope,
    id: string,
  ): { schemaVersion: number; domain: string | null; followupAt: string | null; outcome: unknown; review: unknown } | undefined {
    const r = this.db
      .prepare<
        [string, string, string],
        { schema_version: number; domain: string | null; followup_at: string | null; outcome_json: string | null; review_json: string | null }
      >(
        'SELECT schema_version, domain, followup_at, outcome_json, review_json FROM decision_memo WHERE id = ? AND household_id = ? AND member_id = ?',
      )
      .get(id, scope.householdId, scope.memberId);
    return r
      ? {
          schemaVersion: r.schema_version,
          domain: r.domain,
          followupAt: r.followup_at,
          outcome: parse(r.outcome_json, null),
          review: parse(r.review_json, null),
        }
      : undefined;
  }
  /** 到期该回看、还没复盘的决策。 */
  dueForFollowup(now: string, limit = 20): Array<{ scope: Scope; id: string }> {
    return this.db
      .prepare<[string, number], { id: string; household_id: string; member_id: string }>(
        `SELECT id, household_id, member_id FROM decision_memo
         WHERE followup_at IS NOT NULL AND followup_at <= ? AND reviewed_at IS NULL AND outcome_json IS NULL
         ORDER BY followup_at LIMIT ?`,
      )
      .all(now, limit)
      .map((r) => ({ scope: { householdId: r.household_id, memberId: r.member_id }, id: r.id }));
  }
}

// ===========================================================================
// 主动发现
// ===========================================================================

export type InsightStatus = 'open' | 'delivered' | 'acted' | 'dismissed' | 'muted' | 'expired';
export interface InsightEvidence {
  ref: string;
  text?: string;
}
export interface InsightAction {
  label: string;
  tool?: string;
  args?: Record<string, unknown>;
  /** 交给管家：把这句话作为后台任务 */
  delegate?: string;
}
export interface Insight {
  id: string;
  memberId: string;
  kind: string;
  fingerprint: string;
  title: string;
  body: string;
  evidence: InsightEvidence[];
  impact: number;
  urgency: number;
  confidence: number;
  score: number;
  actions: InsightAction[];
  source: 'detector' | 'model';
  status: InsightStatus;
  createdAt: string;
  updatedAt: string;
}

interface InsightRow {
  id: string;
  member_id: string;
  kind: string;
  fingerprint: string;
  title: string;
  body: string;
  evidence_json: string;
  impact: number;
  urgency: number;
  confidence: number;
  score: number;
  actions_json: string;
  source: 'detector' | 'model';
  status: InsightStatus;
  created_at: string;
  updated_at: string;
}

const toInsight = (r: InsightRow): Insight => ({
  id: r.id,
  memberId: r.member_id,
  kind: r.kind,
  fingerprint: r.fingerprint,
  title: r.title,
  body: r.body,
  evidence: parse<InsightEvidence[]>(r.evidence_json, []),
  impact: r.impact,
  urgency: r.urgency,
  confidence: r.confidence,
  score: r.score,
  actions: parse<InsightAction[]>(r.actions_json, []),
  source: r.source,
  status: r.status,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

export class InsightRepo {
  constructor(private readonly db: Db) {}

  /** 同一指纹在 windowDays 内是否已提过（被“别再提”的永远算提过）。 */
  seen(scope: Scope, fingerprint: string, windowDays = 30, now = new Date()): boolean {
    const since = new Date(now.getTime() - windowDays * 86_400_000).toISOString();
    return (
      (this.db
        .prepare<[string, string, string, string], { n: number }>(
          `SELECT COUNT(*) AS n FROM insight WHERE household_id = ? AND member_id = ? AND fingerprint = ?
             AND (created_at >= ? OR status = 'muted')`,
        )
        .get(scope.householdId, scope.memberId, fingerprint, since)?.n ?? 0) > 0
    );
  }

  create(
    scope: Scope,
    input: Omit<Insight, 'id' | 'memberId' | 'status' | 'createdAt' | 'updatedAt'>,
  ): Insight {
    const now = nowIso();
    const i: Insight = { ...input, id: newId('ins'), memberId: scope.memberId, status: 'open', createdAt: now, updatedAt: now };
    this.db
      .prepare(
        `INSERT INTO insight (id, household_id, member_id, kind, fingerprint, title, body, evidence_json, impact, urgency, confidence, score, actions_json, source, status, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        i.id,
        scope.householdId,
        scope.memberId,
        i.kind,
        i.fingerprint,
        i.title,
        i.body,
        JSON.stringify(i.evidence),
        i.impact,
        i.urgency,
        i.confidence,
        i.score,
        JSON.stringify(i.actions),
        i.source,
        i.status,
        now,
        now,
      );
    return i;
  }

  get(scope: Scope, id: string): Insight | undefined {
    const r = this.db
      .prepare<[string, string, string], InsightRow>(
        'SELECT * FROM insight WHERE id = ? AND household_id = ? AND member_id = ?',
      )
      .get(id, scope.householdId, scope.memberId);
    return r ? toInsight(r) : undefined;
  }

  list(scope: Scope, filter: { status?: InsightStatus[]; limit?: number } = {}): Insight[] {
    const statuses = filter.status ?? ['open', 'delivered'];
    const ph = statuses.map(() => '?').join(',');
    return this.db
      .prepare<unknown[], InsightRow>(
        `SELECT * FROM insight WHERE household_id = ? AND member_id = ? AND status IN (${ph})
         ORDER BY score DESC, created_at DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, ...statuses, filter.limit ?? 30)
      .map(toInsight);
  }

  setStatus(scope: Scope, id: string, status: InsightStatus): Insight | undefined {
    const r = this.db
      .prepare('UPDATE insight SET status = ?, updated_at = ? WHERE id = ? AND household_id = ? AND member_id = ?')
      .run(status, nowIso(), id, scope.householdId, scope.memberId);
    return r.changes > 0 ? this.get(scope, id) : undefined;
  }

  expireOlderThan(days: number, now = new Date()): number {
    const cutoff = new Date(now.getTime() - days * 86_400_000).toISOString();
    return this.db
      .prepare("UPDATE insight SET status = 'expired', updated_at = ? WHERE status IN ('open','delivered') AND created_at < ?")
      .run(now.toISOString(), cutoff).changes;
  }

  weight(scope: Scope, kind: string): number {
    return (
      this.db
        .prepare<[string, string, string], { weight: number }>(
          'SELECT weight FROM insight_weight WHERE household_id = ? AND member_id = ? AND kind = ?',
        )
        .get(scope.householdId, scope.memberId, kind)?.weight ?? 1
    );
  }

  /**
   * 反馈学习：useful / useless 计数；样本 ≥ 5 且“没用”率 > 50% 时权重减半（下限 0.1），
   * “有用”率 ≥ 70% 时权重回升（上限 1.5）。返回新的权重。
   */
  feedback(scope: Scope, kind: string, useful: boolean): number {
    this.db
      .prepare(
        `INSERT INTO insight_weight (household_id, member_id, kind, weight, useful, useless) VALUES (?, ?, ?, 1.0, ?, ?)
         ON CONFLICT(household_id, member_id, kind) DO UPDATE SET useful = useful + excluded.useful, useless = useless + excluded.useless`,
      )
      .run(scope.householdId, scope.memberId, kind, useful ? 1 : 0, useful ? 0 : 1);
    const row = this.db
      .prepare<[string, string, string], { weight: number; useful: number; useless: number }>(
        'SELECT weight, useful, useless FROM insight_weight WHERE household_id = ? AND member_id = ? AND kind = ?',
      )
      .get(scope.householdId, scope.memberId, kind);
    if (!row) return 1;
    const n = row.useful + row.useless;
    let w = row.weight;
    if (n >= 5) {
      if (row.useless / n > 0.5) w = Math.max(0.1, w / 2);
      else if (row.useful / n >= 0.7) w = Math.min(1.5, w * 1.2);
    }
    this.db
      .prepare('UPDATE insight_weight SET weight = ? WHERE household_id = ? AND member_id = ? AND kind = ?')
      .run(w, scope.householdId, scope.memberId, kind);
    return w;
  }

  usefulRates(scope: Scope): Array<{ kind: string; weight: number; useful: number; useless: number }> {
    return this.db
      .prepare<[string, string], { kind: string; weight: number; useful: number; useless: number }>(
        'SELECT kind, weight, useful, useless FROM insight_weight WHERE household_id = ? AND member_id = ? ORDER BY kind',
      )
      .all(scope.householdId, scope.memberId);
  }
}

// ===========================================================================
// 复盘
// ===========================================================================

export type ReviewKind = 'matter' | 'daily' | 'weekly' | 'monthly';
export interface Review {
  id: string;
  kind: ReviewKind;
  period: string;
  title: string;
  body: string;
  actions: InsightAction[];
  evidence: InsightEvidence[];
  createdAt: string;
}

export class ReviewRepo {
  constructor(private readonly db: Db) {}

  exists(scope: Scope, kind: ReviewKind, period: string): boolean {
    return (
      (this.db
        .prepare<[string, string, string, string], { n: number }>(
          'SELECT COUNT(*) AS n FROM review WHERE household_id = ? AND member_id = ? AND kind = ? AND period = ?',
        )
        .get(scope.householdId, scope.memberId, kind, period)?.n ?? 0) > 0
    );
  }

  /** 同一周期只保存一份（重复生成时返回 undefined）。 */
  create(scope: Scope, r: Omit<Review, 'id' | 'createdAt'>): Review | undefined {
    const review: Review = { ...r, id: newId('rev'), createdAt: nowIso() };
    const res = this.db
      .prepare(
        `INSERT OR IGNORE INTO review (id, household_id, member_id, kind, period, title, body, actions_json, evidence_json, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        review.id,
        scope.householdId,
        scope.memberId,
        review.kind,
        review.period,
        review.title,
        review.body,
        JSON.stringify(review.actions),
        JSON.stringify(review.evidence),
        review.createdAt,
      );
    return res.changes > 0 ? review : undefined;
  }

  list(scope: Scope, filter: { kind?: ReviewKind; q?: string; limit?: number } = {}): Review[] {
    const where = ['household_id = @householdId', 'member_id = @memberId'];
    const params: Record<string, unknown> = { ...scope, limit: filter.limit ?? 30 };
    if (filter.kind) {
      where.push('kind = @kind');
      params['kind'] = filter.kind;
    }
    if (filter.q) {
      where.push('(title LIKE @q OR body LIKE @q)');
      params['q'] = `%${filter.q}%`;
    }
    return this.db
      .prepare<
        Record<string, unknown>,
        {
          id: string;
          kind: ReviewKind;
          period: string;
          title: string;
          body: string;
          actions_json: string;
          evidence_json: string;
          created_at: string;
        }
      >(`SELECT * FROM review WHERE ${where.join(' AND ')} ORDER BY created_at DESC LIMIT @limit`)
      .all(params)
      .map((r) => ({
        id: r.id,
        kind: r.kind,
        period: r.period,
        title: r.title,
        body: r.body,
        actions: parse<InsightAction[]>(r.actions_json, []),
        evidence: parse<InsightEvidence[]>(r.evidence_json, []),
        createdAt: r.created_at,
      }));
  }
}

// ===========================================================================
// 多图
// ===========================================================================

export type MediaItemStatus = 'pending' | 'done' | 'failed' | 'skipped';
export interface MediaItem {
  id: string;
  batchId: string;
  idx: number;
  sha256: string;
  mime: string;
  ocrText: string | null;
  visionText: string | null;
  kind: string | null;
  extracted: unknown;
  status: MediaItemStatus;
  error: string | null;
}
export interface MediaBatch {
  id: string;
  memberId: string;
  source: string;
  note: string | null;
  count: number;
  status: 'processing' | 'done' | 'partial' | 'failed';
  summary: string | null;
  analysis: unknown;
  createdAt: string;
  items: MediaItem[];
}

export class MediaRepo {
  constructor(private readonly db: Db) {}

  createBatch(
    scope: Scope,
    input: {
      source: string;
      note?: string;
      items: Array<{ sha256: string; mime: string; ocrText?: string | null }>;
      retentionDays?: number;
    },
  ): MediaBatch {
    const now = nowIso();
    const id = newId('mdb');
    const expires = new Date(Date.now() + (input.retentionDays ?? 30) * 86_400_000).toISOString();
    this.db.transaction(() => {
      this.db
        .prepare(
          `INSERT INTO media_batch (id, household_id, member_id, source, note, count, status, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, 'processing', ?, ?)`,
        )
        .run(id, scope.householdId, scope.memberId, input.source, input.note ?? null, input.items.length, now, now);
      const ins = this.db.prepare(
        `INSERT INTO media_item (id, batch_id, household_id, idx, sha256, mime, ocr_text, status, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?)`,
      );
      input.items.forEach((it, idx) =>
        ins.run(newId('mdi'), id, scope.householdId, idx, it.sha256, it.mime, it.ocrText ?? null, now, expires),
      );
    })();
    return this.getBatch(scope, id) as MediaBatch;
  }

  updateItem(
    itemId: string,
    patch: Partial<Pick<MediaItem, 'visionText' | 'kind' | 'extracted' | 'status' | 'error'>>,
  ): void {
    const sets: string[] = [];
    const params: unknown[] = [];
    if (patch.visionText !== undefined) {
      sets.push('vision_text = ?');
      params.push(patch.visionText);
    }
    if (patch.kind !== undefined) {
      sets.push('kind = ?');
      params.push(patch.kind);
    }
    if (patch.extracted !== undefined) {
      sets.push('extracted_json = ?');
      params.push(JSON.stringify(patch.extracted));
    }
    if (patch.status !== undefined) {
      sets.push('status = ?');
      params.push(patch.status);
    }
    if (patch.error !== undefined) {
      sets.push('error = ?');
      params.push(patch.error);
    }
    if (sets.length === 0) return;
    this.db.prepare(`UPDATE media_item SET ${sets.join(', ')} WHERE id = ?`).run(...params, itemId);
  }

  finishBatch(
    batchId: string,
    status: MediaBatch['status'],
    summary: string | null,
    analysis: unknown,
  ): void {
    this.db
      .prepare('UPDATE media_batch SET status = ?, summary = ?, analysis_json = ?, updated_at = ? WHERE id = ?')
      .run(status, summary, JSON.stringify(analysis ?? null), nowIso(), batchId);
  }

  /** E2b：写入看图抽取结果（类型、结构化字段、摘要、关联事件）。原图不落盘。 */
  setExtract(
    itemId: string,
    x: { imageType: string; extract: unknown; summary: string; lifeEventId?: string | null; phash?: string | null },
  ): void {
    this.db
      .prepare(
        'UPDATE media_item SET image_type = ?, extract_json = ?, summary = ?, life_event_id = COALESCE(?, life_event_id), phash = COALESCE(?, phash) WHERE id = ?',
      )
      .run(x.imageType, JSON.stringify(x.extract), x.summary, x.lifeEventId ?? null, x.phash ?? null, itemId);
  }
  getBatch(scope: Scope, id: string): MediaBatch | undefined {
    const b = this.db
      .prepare<
        [string, string],
        {
          id: string;
          member_id: string;
          source: string;
          note: string | null;
          count: number;
          status: MediaBatch['status'];
          summary: string | null;
          analysis_json: string | null;
          created_at: string;
        }
      >('SELECT * FROM media_batch WHERE id = ? AND household_id = ?')
      .get(id, scope.householdId);
    if (!b || b.member_id !== scope.memberId) return undefined;
    const items = this.db
      .prepare<
        [string],
        {
          id: string;
          batch_id: string;
          idx: number;
          sha256: string;
          mime: string;
          ocr_text: string | null;
          vision_text: string | null;
          kind: string | null;
          extracted_json: string | null;
          status: MediaItemStatus;
          error: string | null;
        }
      >('SELECT * FROM media_item WHERE batch_id = ? ORDER BY idx')
      .all(id)
      .map((r) => ({
        id: r.id,
        batchId: r.batch_id,
        idx: r.idx,
        sha256: r.sha256,
        mime: r.mime,
        ocrText: r.ocr_text,
        visionText: r.vision_text,
        kind: r.kind,
        extracted: parse(r.extracted_json, null),
        status: r.status,
        error: r.error,
      }));
    return {
      id: b.id,
      memberId: b.member_id,
      source: b.source,
      note: b.note,
      count: b.count,
      status: b.status,
      summary: b.summary,
      analysis: parse(b.analysis_json, null),
      createdAt: b.created_at,
      items,
    };
  }

  search(scope: Scope, q: string, limit = 20): Array<{ batchId: string; idx: number; snippet: string; createdAt: string }> {
    const like = `%${q}%`;
    return this.db
      .prepare<
        [string, string, string, string, number],
        { batch_id: string; idx: number; text: string; created_at: string }
      >(
        `SELECT i.batch_id, i.idx, COALESCE(i.vision_text, i.ocr_text, '') AS text, i.created_at
           FROM media_item i JOIN media_batch b ON b.id = i.batch_id
          WHERE b.household_id = ? AND b.member_id = ? AND (i.vision_text LIKE ? OR i.ocr_text LIKE ?)
          ORDER BY i.created_at DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, like, like, limit)
      .map((r) => {
        const at = r.text.indexOf(q);
        return {
          batchId: r.batch_id,
          idx: r.idx,
          snippet: r.text.slice(Math.max(0, at - 40), at + 80),
          createdAt: r.created_at,
        };
      });
  }

  /** 近 days 天的图像转写（主动发现与用户模型的输入）。 */
  recentTexts(scope: Scope, days: number, now = new Date()): Array<{ ref: string; text: string; at: string }> {
    const since = new Date(now.getTime() - days * 86_400_000).toISOString();
    return this.db
      .prepare<[string, string, string], { id: string; text: string; created_at: string }>(
        `SELECT i.id, COALESCE(i.vision_text, i.ocr_text, '') AS text, i.created_at
           FROM media_item i JOIN media_batch b ON b.id = i.batch_id
          WHERE b.household_id = ? AND b.member_id = ? AND i.created_at >= ? AND i.status = 'done'
          ORDER BY i.created_at DESC LIMIT 200`,
      )
      .all(scope.householdId, scope.memberId, since)
      .map((r) => ({ ref: r.id, text: r.text, at: r.created_at }));
  }
}

// ===========================================================================
// 轨迹与手机能力使用审计
// ===========================================================================

export interface TurnTraceInput {
  conversationId?: string | null;
  engine?: string | null;
  model?: string | null;
  context?: unknown;
  calls?: unknown[];
  firstTokenMs?: number | null;
  totalMs?: number | null;
  status: string;
  issues?: Array<{ code: string; detail?: string }>;
  /** 本轮估算费用（元）与 token（需求 18.3） */
  costCny?: number;
  promptTokens?: number;
  outputTokens?: number;
  /** 本轮结果卡（经审计核对后的） */
  resultCard?: unknown;
}

export class TraceRepo {
  constructor(private readonly db: Db) {}

  add(scope: Scope, t: TurnTraceInput): string {
    const id = newId('trc');
    this.db
      .prepare(
        `INSERT INTO turn_trace (id, household_id, member_id, conversation_id, engine, model, context_json, calls_json, first_token_ms, total_ms, status, issues_json, created_at, cost_cny, prompt_tokens, output_tokens, result_card_json)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        t.conversationId ?? null,
        t.engine ?? null,
        t.model ?? null,
        t.context === undefined ? null : JSON.stringify(t.context),
        JSON.stringify(t.calls ?? []),
        t.firstTokenMs ?? null,
        t.totalMs ?? null,
        t.status,
        JSON.stringify(t.issues ?? []),
        nowIso(),
        t.costCny ?? 0,
        t.promptTokens ?? 0,
        t.outputTokens ?? 0,
        t.resultCard === undefined ? null : JSON.stringify(t.resultCard),
      );
    return id;
  }

  recent(scope: Scope, limit = 20): Array<TurnTraceInput & { id: string; createdAt: string }> {
    return this.db
      .prepare<
        [string, string, number],
        {
          id: string;
          conversation_id: string | null;
          engine: string | null;
          model: string | null;
          context_json: string | null;
          calls_json: string;
          first_token_ms: number | null;
          total_ms: number | null;
          status: string;
          issues_json: string;
          created_at: string;
          cost_cny: number;
          prompt_tokens: number;
          output_tokens: number;
          result_card_json: string | null;
        }
      >('SELECT * FROM turn_trace WHERE household_id = ? AND member_id = ? ORDER BY created_at DESC LIMIT ?')
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => ({
        id: r.id,
        conversationId: r.conversation_id,
        engine: r.engine,
        model: r.model,
        context: parse(r.context_json, null),
        calls: parse<unknown[]>(r.calls_json, []),
        firstTokenMs: r.first_token_ms,
        totalMs: r.total_ms,
        status: r.status,
        issues: parse(r.issues_json, []),
        costCny: r.cost_cny,
        promptTokens: r.prompt_tokens,
        outputTokens: r.output_tokens,
        resultCard: parse(r.result_card_json, undefined),
        createdAt: r.created_at,
      }));
  }

  /** 最近 N 轮的首字 / 总耗时分位数（性能目标验证，需求 20.3）。 */
  latency(scope: Scope, limit = 200): { n: number; firstTokenP50: number | null; firstTokenP95: number | null; totalP50: number | null; totalP95: number | null } {
    const rows = this.db
      .prepare<[string, string, number], { first_token_ms: number | null; total_ms: number | null }>(
        "SELECT first_token_ms, total_ms FROM turn_trace WHERE household_id = ? AND member_id = ? AND status = 'complete' ORDER BY created_at DESC LIMIT ?",
      )
      .all(scope.householdId, scope.memberId, limit);
    const pct = (xs: number[], p: number): number | null => {
      if (xs.length === 0) return null;
      const s = [...xs].sort((a, b) => a - b);
      return s[Math.min(s.length - 1, Math.floor((p / 100) * s.length))] ?? null;
    };
    const first = rows.map((r) => r.first_token_ms).filter((x): x is number => x !== null);
    const total = rows.map((r) => r.total_ms).filter((x): x is number => x !== null);
    return { n: rows.length, firstTokenP50: pct(first, 50), firstTokenP95: pct(first, 95), totalP50: pct(total, 50), totalP95: pct(total, 95) };
  }
}

export class DeviceUsageRepo {
  constructor(private readonly db: Db) {}

  add(scope: Scope, e: { capability: string; reason?: string; actor: string; at?: string }): void {
    this.db
      .prepare(
        'INSERT INTO device_usage_audit (id, household_id, member_id, capability, reason, actor, at) VALUES (?, ?, ?, ?, ?, ?, ?)',
      )
      .run(newId('dua'), scope.householdId, scope.memberId, e.capability, e.reason ?? null, e.actor, e.at ?? nowIso());
  }

  recent(scope: Scope, limit = 100): Array<{ capability: string; reason: string | null; actor: string; at: string }> {
    return this.db
      .prepare<[string, string, number], { capability: string; reason: string | null; actor: string; at: string }>(
        'SELECT capability, reason, actor, at FROM device_usage_audit WHERE household_id = ? AND member_id = ? ORDER BY at DESC LIMIT ?',
      )
      .all(scope.householdId, scope.memberId, limit);
  }
}

export class SkillStateRepo {
  constructor(private readonly db: Db) {}

  enabled(id: string): boolean {
    return (
      this.db.prepare<[string], { enabled: number }>('SELECT enabled FROM skill_state WHERE id = ?').get(id)?.enabled !==
      0
    );
  }

  setEnabled(id: string, enabled: boolean): void {
    this.db
      .prepare(
        'INSERT INTO skill_state (id, enabled) VALUES (?, ?) ON CONFLICT(id) DO UPDATE SET enabled = excluded.enabled',
      )
      .run(id, enabled ? 1 : 0);
  }

  recordTest(id: string, ok: boolean): void {
    this.db
      .prepare(
        `INSERT INTO skill_state (id, enabled, last_test_at, last_test_ok) VALUES (?, 1, ?, ?)
         ON CONFLICT(id) DO UPDATE SET last_test_at = excluded.last_test_at, last_test_ok = excluded.last_test_ok`,
      )
      .run(id, nowIso(), ok ? 1 : 0);
  }

  all(): Array<{ id: string; enabled: boolean; lastTestAt: string | null; lastTestOk: boolean | null }> {
    return this.db
      .prepare<[], { id: string; enabled: number; last_test_at: string | null; last_test_ok: number | null }>(
        'SELECT * FROM skill_state ORDER BY id',
      )
      .all()
      .map((r) => ({
        id: r.id,
        enabled: r.enabled !== 0,
        lastTestAt: r.last_test_at,
        lastTestOk: r.last_test_ok === null ? null : r.last_test_ok !== 0,
      }));
  }
}
