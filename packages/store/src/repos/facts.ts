import { newId, nowIso } from '@hearth/core';
import type { FactKind } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

export interface FactSource {
  id: string;
  lifeEventId: string | null;
  field: string | null;
  label: string | null;
  createdAt: string;
}

export interface Fact {
  id: string;
  kind: FactKind;
  title: string;
  attrs: Record<string, unknown>;
  confidence: number;
  verifiedAt: string | null;
  status: 'active' | 'archived';
  dedupeKey: string;
  dueAt: string | null;
  amountCents: number | null;
  occurredAt: string | null;
  createdAt: string;
  updatedAt: string;
}

interface Row {
  id: string;
  kind: FactKind;
  title: string;
  attrs_json: string;
  confidence: number;
  verified_at: string | null;
  status: 'active' | 'archived';
  dedupe_key: string;
  due_at: string | null;
  amount_cents: number | null;
  occurred_at: string | null;
  created_at: string;
  updated_at: string;
}

const COLS =
  'id, kind, title, attrs_json, confidence, verified_at, status, dedupe_key, due_at, amount_cents, occurred_at, created_at, updated_at';

const toFact = (r: Row): Fact => ({
  id: r.id,
  kind: r.kind,
  title: r.title,
  attrs: JSON.parse(r.attrs_json) as Record<string, unknown>,
  confidence: r.confidence,
  verifiedAt: r.verified_at,
  status: r.status,
  dedupeKey: r.dedupe_key,
  dueAt: r.due_at,
  amountCents: r.amount_cents,
  occurredAt: r.occurred_at,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

export interface FactWrite {
  kind: FactKind;
  title: string;
  attrs: Record<string, unknown>;
  confidence: number;
  dedupeKey: string;
  dueAt?: string | null;
  amountCents?: number | null;
  occurredAt?: string | null;
  verifiedAt?: string | null;
  status?: 'active' | 'archived';
}

/** 事实层存储（EVOLUTION_DESIGN §2.2）。合并规则在 gateway/src/facts/merge.ts，这里只做读写原语。 */
export class FactRepo {
  constructor(private readonly db: Db) {}

  get(scope: Scope, id: string): Fact | undefined {
    const row = this.db
      .prepare<[string, string, string], Row>(
        `SELECT ${COLS} FROM fact WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .get(id, scope.householdId, scope.memberId);
    return row ? toFact(row) : undefined;
  }

  findActive(scope: Scope, kind: FactKind, dedupeKey: string): Fact | undefined {
    const row = this.db
      .prepare<[string, string, string, string], Row>(
        `SELECT ${COLS} FROM fact WHERE household_id = ? AND member_id = ? AND kind = ? AND dedupe_key = ? AND status = 'active'`,
      )
      .get(scope.householdId, scope.memberId, kind, dedupeKey);
    return row ? toFact(row) : undefined;
  }

  insert(scope: Scope, w: FactWrite): Fact {
    const id = newId('fct');
    const now = nowIso();
    this.db
      .prepare(
        `INSERT INTO fact (id, household_id, member_id, kind, title, attrs_json, confidence, verified_at, status,
           dedupe_key, due_at, amount_cents, occurred_at, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        w.kind,
        w.title,
        JSON.stringify(w.attrs),
        w.confidence,
        w.verifiedAt ?? null,
        w.status ?? 'active',
        w.dedupeKey,
        w.dueAt ?? null,
        w.amountCents ?? null,
        w.occurredAt ?? null,
        now,
        now,
      );
    const fresh = this.get(scope, id);
    if (!fresh) throw new Error('fact 写入后读回失败');
    return fresh;
  }

  update(
    scope: Scope,
    id: string,
    patch: Partial<Pick<FactWrite, 'title' | 'attrs' | 'confidence' | 'verifiedAt' | 'dueAt' | 'status'>>,
  ): Fact | undefined {
    const cur = this.get(scope, id);
    if (!cur) return undefined;
    this.db
      .prepare(
        `UPDATE fact SET title = ?, attrs_json = ?, confidence = ?, verified_at = ?, due_at = ?, status = ?, updated_at = ?
         WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .run(
        patch.title ?? cur.title,
        JSON.stringify(patch.attrs ?? cur.attrs),
        patch.confidence ?? cur.confidence,
        patch.verifiedAt === undefined ? cur.verifiedAt : patch.verifiedAt,
        patch.dueAt === undefined ? cur.dueAt : patch.dueAt,
        patch.status ?? cur.status,
        nowIso(),
        id,
        scope.householdId,
        scope.memberId,
      );
    return this.get(scope, id);
  }

  addSource(factId: string, src: { lifeEventId?: string | null; field?: string | null; label?: string | null }): void {
    this.db
      .prepare('INSERT INTO fact_source (id, fact_id, life_event_id, field, label, created_at) VALUES (?, ?, ?, ?, ?, ?)')
      .run(newId('fsr'), factId, src.lifeEventId ?? null, src.field ?? null, src.label ?? null, nowIso());
  }

  sources(factId: string): FactSource[] {
    return this.db
      .prepare<
        [string],
        { id: string; life_event_id: string | null; field: string | null; label: string | null; created_at: string }
      >('SELECT id, life_event_id, field, label, created_at FROM fact_source WHERE fact_id = ? ORDER BY created_at')
      .all(factId)
      .map((r) => ({
        id: r.id,
        lifeEventId: r.life_event_id,
        field: r.field,
        label: r.label,
        createdAt: r.created_at,
      }));
  }

  list(
    scope: Scope,
    filter: { kind?: FactKind; q?: string; status?: 'active' | 'archived'; dueWithinDays?: number; limit?: number } = {},
  ): Fact[] {
    const where = ['household_id = @h', 'member_id = @m', 'status = @status'];
    const params: Record<string, unknown> = {
      h: scope.householdId,
      m: scope.memberId,
      status: filter.status ?? 'active',
      limit: Math.min(filter.limit ?? 50, 200),
    };
    if (filter.kind) {
      where.push('kind = @kind');
      params['kind'] = filter.kind;
    }
    if (filter.q) {
      where.push('(title LIKE @q OR attrs_json LIKE @q)');
      params['q'] = `%${filter.q.replace(/[%_]/g, '')}%`;
    }
    if (filter.dueWithinDays !== undefined) {
      where.push('due_at IS NOT NULL AND due_at <= @dueTo');
      params['dueTo'] = new Date(Date.now() + filter.dueWithinDays * 86_400_000).toISOString();
    }
    return this.db
      .prepare<Record<string, unknown>, Row>(
        `SELECT ${COLS} FROM fact WHERE ${where.join(' AND ')}
         ORDER BY CASE WHEN due_at IS NULL THEN 1 ELSE 0 END, due_at, updated_at DESC LIMIT @limit`,
      )
      .all(params)
      .map(toFact);
  }

  /** 各种类的条数与“信息完整”的条数（完整的判定由调用方传入的谓词给出）。 */
  countByKind(scope: Scope): Record<string, number> {
    const rows = this.db
      .prepare<[string, string], { kind: string; n: number }>(
        `SELECT kind, COUNT(*) AS n FROM fact WHERE household_id = ? AND member_id = ? AND status = 'active' GROUP BY kind`,
      )
      .all(scope.householdId, scope.memberId);
    return Object.fromEntries(rows.map((r) => [r.kind, r.n]));
  }
}
