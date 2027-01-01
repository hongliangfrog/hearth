import { newId, nowIso } from '@hearth/core';
import type { AdviceVersion, DisciplineId, SubjectKind } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/** advice 表的一行（disciplines_json 已解析成 DisciplineId[]）。 */
export interface StoredAdvice {
  id: string;
  householdId: string;
  memberId: string;
  subjectKind: SubjectKind;
  subjectId: string;
  subjectTitle: string;
  fingerprint: string;
  disciplines: DisciplineId[];
  conversationId: string;
  status: 'generating' | 'ready' | 'failed';
  currentVersion: number;
  taskId: string | null;
  error: string | null;
  createdAt: string;
  updatedAt: string;
}

interface Row {
  id: string;
  household_id: string;
  member_id: string;
  subject_kind: string;
  subject_id: string;
  subject_title: string;
  fingerprint: string;
  disciplines_json: string;
  conversation_id: string;
  status: 'generating' | 'ready' | 'failed';
  current_version: number;
  task_id: string | null;
  error: string | null;
  created_at: string;
  updated_at: string;
}

const COLS =
  'id, household_id, member_id, subject_kind, subject_id, subject_title, fingerprint, ' +
  'disciplines_json, conversation_id, status, current_version, task_id, error, created_at, updated_at';

const toAdvice = (r: Row): StoredAdvice => ({
  id: r.id,
  householdId: r.household_id,
  memberId: r.member_id,
  subjectKind: r.subject_kind as SubjectKind,
  subjectId: r.subject_id,
  subjectTitle: r.subject_title,
  fingerprint: r.fingerprint,
  disciplines: JSON.parse(r.disciplines_json) as DisciplineId[],
  conversationId: r.conversation_id,
  status: r.status,
  currentVersion: r.current_version,
  taskId: r.task_id,
  error: r.error,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

export interface AdviceCreateInput {
  subjectKind: SubjectKind;
  subjectId: string;
  subjectTitle: string;
  fingerprint: string;
  disciplines: DisciplineId[];
  conversationId: string;
}

/**
 * 专家顾问存储层（R06 M7 / SPEC §13.4）。所有查询都按 scope 过滤，绝不跨主人取建议。
 * 版本号只在本层的 addVersion 事务里生成（= current_version + 1），引擎不填（§14.20）。
 */
export class AdviceRepo {
  constructor(private readonly db: Db) {}

  create(scope: Scope, input: AdviceCreateInput): StoredAdvice {
    const id = newId('adv');
    const at = nowIso();
    this.db
      .prepare(
        `INSERT INTO advice (id, household_id, member_id, subject_kind, subject_id, subject_title,
           fingerprint, disciplines_json, conversation_id, status, current_version, created_at, updated_at)
         VALUES (@id, @household_id, @member_id, @subject_kind, @subject_id, @subject_title,
           @fingerprint, @disciplines_json, @conversation_id, 'generating', 0, @created_at, @updated_at)`,
      )
      .run({
        id,
        household_id: scope.householdId,
        member_id: scope.memberId,
        subject_kind: input.subjectKind,
        subject_id: input.subjectId,
        subject_title: input.subjectTitle,
        fingerprint: input.fingerprint,
        disciplines_json: JSON.stringify(input.disciplines),
        conversation_id: input.conversationId,
        created_at: at,
        updated_at: at,
      });
    const row = this.getRow(scope, id);
    if (!row) throw new Error('advice insert failed');
    return toAdvice(row);
  }

  get(scope: Scope, id: string): StoredAdvice | undefined {
    const row = this.getRow(scope, id);
    return row ? toAdvice(row) : undefined;
  }

  bySubject(scope: Scope, kind: SubjectKind, subjectId: string): StoredAdvice | undefined {
    const row = this.db
      .prepare<Record<string, unknown>, Row>(
        `SELECT ${COLS} FROM advice
         WHERE household_id = @householdId AND member_id = @memberId
           AND subject_kind = @kind AND subject_id = @subjectId`,
      )
      .get({ ...scope, kind, subjectId });
    return row ? toAdvice(row) : undefined;
  }

  byConversation(scope: Scope, conversationId: string): StoredAdvice | undefined {
    const row = this.db
      .prepare<Record<string, unknown>, Row>(
        `SELECT ${COLS} FROM advice
         WHERE household_id = @householdId AND member_id = @memberId AND conversation_id = @cid`,
      )
      .get({ ...scope, cid: conversationId });
    return row ? toAdvice(row) : undefined;
  }

  /** 某家庭仍在 generating 的全部建议（进程重启时恢复 generatingConversations 用；跨成员）。 */
  listGenerating(householdId: string): StoredAdvice[] {
    return this.db
      .prepare<[string], Row>(
        `SELECT ${COLS} FROM advice WHERE household_id = ? AND status = 'generating'`,
      )
      .all(householdId)
      .map(toAdvice);
  }

  setTask(scope: Scope, id: string, taskId: string): void {
    this.db
      .prepare('UPDATE advice SET task_id = ?, updated_at = ? WHERE id = ? AND household_id = ? AND member_id = ?')
      .run(taskId, nowIso(), id, scope.householdId, scope.memberId);
  }

  setStatus(scope: Scope, id: string, status: 'generating' | 'ready' | 'failed', error?: string): void {
    this.db
      .prepare('UPDATE advice SET status = ?, error = ?, updated_at = ? WHERE id = ? AND household_id = ? AND member_id = ?')
      .run(status, error ?? null, nowIso(), id, scope.householdId, scope.memberId);
  }

  /** 事务内：version = current_version + 1，插 advice_version，更新 current_version/status=ready/updated_at。 */
  addVersion(scope: Scope, id: string, payload: AdviceVersion, sourceEngine: string | null): number {
    const next = this.db.transaction(() => {
      const current = this.getRow(scope, id);
      if (!current) throw new Error('advice not found');
      const v = current.current_version + 1;
      const at = nowIso();
      this.db
        .prepare(
          `INSERT INTO advice_version (advice_id, version, payload_json, source_engine, created_at)
           VALUES (?, ?, ?, ?, ?)`,
        )
        .run(id, v, JSON.stringify(payload), sourceEngine, at);
      this.db
        .prepare("UPDATE advice SET current_version = ?, status = 'ready', error = NULL, updated_at = ? WHERE id = ? AND household_id = ? AND member_id = ?")
        .run(v, at, id, scope.householdId, scope.memberId);
      return v;
    });
    return next();
  }

  version(
    scope: Scope,
    id: string,
    v: number,
  ): { payload: AdviceVersion; createdAt: string; sourceEngine: string | null } | undefined {
    // 先确认 advice 属于本人，再取版本（版本表本身不带 household/member 列）。
    if (!this.getRow(scope, id)) return undefined;
    const row = this.db
      .prepare<
        [string, number],
        { payload_json: string; created_at: string; source_engine: string | null }
      >('SELECT payload_json, created_at, source_engine FROM advice_version WHERE advice_id = ? AND version = ?')
      .get(id, v);
    return row
      ? { payload: JSON.parse(row.payload_json) as AdviceVersion, createdAt: row.created_at, sourceEngine: row.source_engine }
      : undefined;
  }

  versions(scope: Scope, id: string): Array<{ version: number; createdAt: string; changeNote: string | null }> {
    if (!this.getRow(scope, id)) return [];
    return this.db
      .prepare<[string], { version: number; created_at: string; payload_json: string }>(
        'SELECT version, created_at, payload_json FROM advice_version WHERE advice_id = ? ORDER BY version DESC',
      )
      .all(id)
      .map((r) => {
        const payload = JSON.parse(r.payload_json) as AdviceVersion;
        return { version: r.version, createdAt: r.created_at, changeNote: payload.changeNote ?? null };
      });
  }

  /** 重生成：换指纹/标题/预选并回到 generating，沿用原会话与已有版本（current_version 不清零）。 */
  refresh(scope: Scope, id: string, fingerprint: string, subjectTitle: string, disciplines: DisciplineId[]): void {
    this.db
      .prepare(
        `UPDATE advice SET fingerprint = ?, subject_title = ?, disciplines_json = ?,
           status = 'generating', error = NULL, updated_at = ?
         WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .run(fingerprint, subjectTitle, JSON.stringify(disciplines), nowIso(), id, scope.householdId, scope.memberId);
  }

  /** 批量取徽标（列表页用）：按 (kind,id) 命中本范围内的 advice；未建的 kind:id 不出现。 */
  summaries(scope: Scope, refs: Array<{ kind: SubjectKind; id: string }>): StoredAdvice[] {
    if (refs.length === 0) return [];
    const out: StoredAdvice[] = [];
    const stmt = this.db.prepare<Record<string, unknown>, Row>(
      `SELECT ${COLS} FROM advice
       WHERE household_id = @householdId AND member_id = @memberId
         AND subject_kind = @kind AND subject_id = @subjectId LIMIT 1`,
    );
    for (const ref of refs) {
      const row = stmt.get({ ...scope, kind: ref.kind, subjectId: ref.id });
      if (row) out.push(toAdvice(row));
    }
    return out;
  }

  private getRow(scope: Scope, id: string): Row | undefined {
    return this.db
      .prepare<[string, string, string], Row>(
        `SELECT ${COLS} FROM advice WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .get(id, scope.householdId, scope.memberId);
  }
}
