import { createHash } from 'node:crypto';
import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

export type LifeEventSource = 'sms' | 'notification' | 'observation' | 'image' | 'calendar' | 'owner';
export type LifeEventStatus = 'new' | 'extracted' | 'merged' | 'ignored' | 'failed';

export interface LifeEvent {
  id: string;
  source: string;
  sourceId: string;
  fingerprint: string;
  tier: 'P1' | 'P2';
  title: string | null;
  body: string;
  fields: Record<string, unknown>;
  extractor: 'rule' | 'llm' | 'vision' | 'owner';
  status: LifeEventStatus;
  mergedInto: string | null;
  occurredAt: string;
  createdAt: string;
  expiresAt: string;
}

export interface LifeEventInput {
  source: LifeEventSource | string;
  sourceId: string;
  tier?: 'P1' | 'P2';
  title?: string | null;
  body: string;
  fields?: Record<string, unknown>;
  extractor?: LifeEvent['extractor'];
  occurredAt?: string;
}

interface Row {
  id: string;
  source: string;
  source_id: string;
  fingerprint: string;
  tier: 'P1' | 'P2';
  title: string | null;
  body: string;
  fields_json: string;
  extractor: LifeEvent['extractor'];
  status: LifeEventStatus;
  merged_into: string | null;
  occurred_at: string;
  created_at: string;
  expires_at: string;
}

const COLS =
  'id, source, source_id, fingerprint, tier, title, body, fields_json, extractor, status, merged_into, occurred_at, created_at, expires_at';

const toEvent = (r: Row): LifeEvent => ({
  id: r.id,
  source: r.source,
  sourceId: r.source_id,
  fingerprint: r.fingerprint,
  tier: r.tier,
  title: r.title,
  body: r.body,
  fields: JSON.parse(r.fields_json) as Record<string, unknown>,
  extractor: r.extractor,
  status: r.status,
  mergedInto: r.merged_into,
  occurredAt: r.occurred_at,
  createdAt: r.created_at,
  expiresAt: r.expires_at,
});

/** 规范化文本后取 sha256 前 16 位，用于跨来源去重。 */
export function fingerprintOf(text: string): string {
  const norm = text.toLowerCase().replace(/[\s\p{P}\p{S}]+/gu, '');
  return createHash('sha256').update(norm).digest('hex').slice(0, 16);
}

export const MERGE_WINDOW_MS = 72 * 3_600_000;
export const LIFE_EVENT_TTL_MS = 30 * 86_400_000;

/**
 * 统一入口表（EVOLUTION_DESIGN §2.1）。
 * add：先按 (source, source_id) 查重，再在 72 小时内按指纹合并，否则新建。
 */
export class LifeEventRepo {
  constructor(private readonly db: Db) {}

  get(scope: Scope, id: string): LifeEvent | undefined {
    const row = this.db
      .prepare<[string, string, string], Row>(
        `SELECT ${COLS} FROM life_event WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .get(id, scope.householdId, scope.memberId);
    return row ? toEvent(row) : undefined;
  }

  findBySource(scope: Scope, source: string, sourceId: string): LifeEvent | undefined {
    const row = this.db
      .prepare<[string, string, string, string], Row>(
        `SELECT ${COLS} FROM life_event WHERE household_id = ? AND member_id = ? AND source = ? AND source_id = ?`,
      )
      .get(scope.householdId, scope.memberId, source, sourceId);
    return row ? toEvent(row) : undefined;
  }

  /** 72 小时内同指纹、且不是被合并掉的那条。 */
  findRecentByFingerprint(scope: Scope, fingerprint: string, now = new Date()): LifeEvent | undefined {
    const since = new Date(now.getTime() - MERGE_WINDOW_MS).toISOString();
    const row = this.db
      .prepare<[string, string, string, string], Row>(
        `SELECT ${COLS} FROM life_event
         WHERE household_id = ? AND member_id = ? AND fingerprint = ? AND created_at >= ? AND status != 'merged'
         ORDER BY created_at LIMIT 1`,
      )
      .get(scope.householdId, scope.memberId, fingerprint, since);
    return row ? toEvent(row) : undefined;
  }

  add(
    scope: Scope,
    input: LifeEventInput,
    now = new Date(),
  ): { event: LifeEvent; created: boolean; merged: boolean } {
    return this.db.transaction(() => {
      const dup = this.findBySource(scope, input.source, input.sourceId);
      if (dup) return { event: dup, created: false, merged: dup.status === 'merged' };
      const fp = fingerprintOf(`${input.title ?? ''}${input.body}`);
      const twin = this.findRecentByFingerprint(scope, fp, now);
      const id = newId('lev');
      const created = now.toISOString();
      const row = {
        id,
        source: input.source,
        sourceId: input.sourceId,
        fp,
        tier: input.tier ?? 'P2',
        title: input.title ?? null,
        body: input.body.slice(0, 4000),
        fields: JSON.stringify(input.fields ?? {}),
        extractor: input.extractor ?? 'rule',
        status: twin ? 'merged' : 'new',
        mergedInto: twin?.id ?? null,
        occurredAt: input.occurredAt ?? created,
        created,
        expires: new Date(now.getTime() + LIFE_EVENT_TTL_MS).toISOString(),
      };
      this.db
        .prepare(
          `INSERT INTO life_event (id, household_id, member_id, source, source_id, fingerprint, tier, title, body,
             fields_json, extractor, status, merged_into, occurred_at, created_at, expires_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        )
        .run(
          row.id,
          scope.householdId,
          scope.memberId,
          row.source,
          row.sourceId,
          row.fp,
          row.tier,
          row.title,
          row.body,
          row.fields,
          row.extractor,
          row.status,
          row.mergedInto,
          row.occurredAt,
          row.created,
          row.expires,
        );
      const event = this.get(scope, id);
      if (!event) throw new Error('life_event 写入后读回失败');
      return { event, created: true, merged: twin !== undefined };
    })();
  }

  setStatus(scope: Scope, id: string, status: LifeEventStatus, fields?: Record<string, unknown>): void {
    if (fields) {
      this.db
        .prepare(
          'UPDATE life_event SET status = ?, fields_json = ? WHERE id = ? AND household_id = ? AND member_id = ?',
        )
        .run(status, JSON.stringify(fields), id, scope.householdId, scope.memberId);
    } else {
      this.db
        .prepare('UPDATE life_event SET status = ? WHERE id = ? AND household_id = ? AND member_id = ?')
        .run(status, id, scope.householdId, scope.memberId);
    }
  }

  /** 待 LLM 补抽的事件（规则没覆盖的）。 */
  pendingForLlm(scope: Scope, limit = 10): LifeEvent[] {
    return this.db
      .prepare<[string, string, number], Row>(
        `SELECT ${COLS} FROM life_event
         WHERE household_id = ? AND member_id = ? AND status = 'new' AND extractor = 'llm'
         ORDER BY created_at LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, limit)
      .map(toEvent);
  }

  /** 最近的上行内容（隐私面板）。 */
  recent(scope: Scope, hours = 24, limit = 100): LifeEvent[] {
    const since = new Date(Date.now() - hours * 3_600_000).toISOString();
    return this.db
      .prepare<[string, string, string, number], Row>(
        `SELECT ${COLS} FROM life_event WHERE household_id = ? AND member_id = ? AND created_at >= ?
         ORDER BY created_at DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, since, limit)
      .map(toEvent);
  }

  delete(scope: Scope, id: string): boolean {
    return (
      this.db
        .prepare('DELETE FROM life_event WHERE id = ? AND household_id = ? AND member_id = ?')
        .run(id, scope.householdId, scope.memberId).changes > 0
    );
  }

  purgeExpired(): number {
    return this.db.prepare('DELETE FROM life_event WHERE expires_at <= ?').run(nowIso()).changes;
  }
}
