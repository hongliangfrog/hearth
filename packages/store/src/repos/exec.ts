import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

export type ExecLevel = 'L0' | 'L1' | 'L2' | 'L3';
export type ExecPlanStatus =
  | 'planned'
  | 'awaiting_confirm'
  | 'running'
  | 'awaiting_evidence'
  | 'done'
  | 'unconfirmed'
  | 'failed'
  | 'cancelled';
export type ExecStepStatus = 'pending' | 'running' | 'awaiting_evidence' | 'done' | 'unconfirmed' | 'failed';
export type EvidenceKind =
  | 'calendar_written'
  | 'alarm_set'
  | 'sms_sent'
  | 'screen_text'
  | 'reply_received'
  | 'owner_confirm';

export interface ExecStep {
  id: string;
  planId: string;
  idx: number;
  title: string;
  action: string;
  args: Record<string, unknown>;
  evidenceKind: EvidenceKind;
  evidenceArg: string | null;
  status: ExecStepStatus;
  resultText: string | null;
  evidenceText: string | null;
  deadlineAt: string | null;
  startedAt: string | null;
  finishedAt: string | null;
}

export interface ExecPlan {
  id: string;
  matterId: string | null;
  title: string;
  level: ExecLevel;
  status: ExecPlanStatus;
  error: string | null;
  createdAt: string;
  updatedAt: string;
  steps: ExecStep[];
}

export interface ExecStepInput {
  title: string;
  action: string;
  args?: Record<string, unknown>;
  evidenceKind: EvidenceKind;
  evidenceArg?: string;
  /** 取证等待的毫秒数；默认 10 分钟 */
  waitMs?: number;
}

interface PlanRow {
  id: string;
  matter_id: string | null;
  title: string;
  level: ExecLevel;
  status: ExecPlanStatus;
  error: string | null;
  created_at: string;
  updated_at: string;
}
interface StepRow {
  id: string;
  plan_id: string;
  idx: number;
  title: string;
  action: string;
  args_json: string;
  evidence_kind: EvidenceKind;
  evidence_arg: string | null;
  status: ExecStepStatus;
  result_text: string | null;
  evidence_text: string | null;
  deadline_at: string | null;
  started_at: string | null;
  finished_at: string | null;
}

const toStep = (r: StepRow): ExecStep => ({
  id: r.id,
  planId: r.plan_id,
  idx: r.idx,
  title: r.title,
  action: r.action,
  args: JSON.parse(r.args_json) as Record<string, unknown>,
  evidenceKind: r.evidence_kind,
  evidenceArg: r.evidence_arg,
  status: r.status,
  resultText: r.result_text,
  evidenceText: r.evidence_text,
  deadlineAt: r.deadline_at,
  startedAt: r.started_at,
  finishedAt: r.finished_at,
});

const PLAN_COLS = 'id, matter_id, title, level, status, error, created_at, updated_at';
const STEP_COLS =
  'id, plan_id, idx, title, action, args_json, evidence_kind, evidence_arg, status, result_text, evidence_text, deadline_at, started_at, finished_at';

/** 执行计划存储（EVOLUTION_DESIGN §2.6）。状态机在 gateway/src/exec/service.ts。 */
export class ExecRepo {
  constructor(private readonly db: Db) {}

  create(
    scope: Scope,
    input: { matterId?: string | null; title: string; level: ExecLevel; steps: ExecStepInput[] },
  ): ExecPlan {
    return this.db.transaction(() => {
      const id = newId('exp');
      const now = nowIso();
      this.db
        .prepare(
          `INSERT INTO exec_plan (id, household_id, member_id, matter_id, title, level, status, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, 'planned', ?, ?)`,
        )
        .run(id, scope.householdId, scope.memberId, input.matterId ?? null, input.title, input.level, now, now);
      const ins = this.db.prepare(
        `INSERT INTO exec_step (id, plan_id, idx, title, action, args_json, evidence_kind, evidence_arg)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
      );
      input.steps.forEach((s, idx) =>
        ins.run(
          newId('exs'),
          id,
          idx,
          s.title,
          s.action,
          JSON.stringify({ ...(s.args ?? {}), __waitMs: s.waitMs }),
          s.evidenceKind,
          s.evidenceArg ?? null,
        ),
      );
      const fresh = this.get(scope, id);
      if (!fresh) throw new Error('exec_plan 写入后读回失败');
      return fresh;
    })();
  }

  get(scope: Scope, id: string): ExecPlan | undefined {
    const p = this.db
      .prepare<[string, string, string], PlanRow>(
        `SELECT ${PLAN_COLS} FROM exec_plan WHERE id = ? AND household_id = ? AND member_id = ?`,
      )
      .get(id, scope.householdId, scope.memberId);
    if (!p) return undefined;
    const steps = this.db
      .prepare<[string], StepRow>(`SELECT ${STEP_COLS} FROM exec_step WHERE plan_id = ? ORDER BY idx`)
      .all(id)
      .map(toStep);
    return {
      id: p.id,
      matterId: p.matter_id,
      title: p.title,
      level: p.level,
      status: p.status,
      error: p.error,
      createdAt: p.created_at,
      updatedAt: p.updated_at,
      steps,
    };
  }

  setStatus(scope: Scope, id: string, status: ExecPlanStatus, error?: string): void {
    this.db
      .prepare(
        'UPDATE exec_plan SET status = ?, error = ?, updated_at = ? WHERE id = ? AND household_id = ? AND member_id = ?',
      )
      .run(status, error ?? null, nowIso(), id, scope.householdId, scope.memberId);
  }

  updateStep(
    stepId: string,
    patch: Partial<{
      status: ExecStepStatus;
      resultText: string | null;
      evidenceText: string | null;
      deadlineAt: string | null;
      started: boolean;
      finished: boolean;
    }>,
  ): void {
    const cur = this.db.prepare<[string], StepRow>(`SELECT ${STEP_COLS} FROM exec_step WHERE id = ?`).get(stepId);
    if (!cur) return;
    const now = nowIso();
    this.db
      .prepare(
        `UPDATE exec_step SET status = ?, result_text = ?, evidence_text = ?, deadline_at = ?, started_at = ?, finished_at = ?
         WHERE id = ?`,
      )
      .run(
        patch.status ?? cur.status,
        patch.resultText === undefined ? cur.result_text : patch.resultText,
        patch.evidenceText === undefined ? cur.evidence_text : patch.evidenceText,
        patch.deadlineAt === undefined ? cur.deadline_at : patch.deadlineAt,
        patch.started ? (cur.started_at ?? now) : cur.started_at,
        patch.finished ? now : cur.finished_at,
        stepId,
      );
  }

  /** 正在等证据的计划（超时扫描用）。 */
  awaitingEvidence(limit = 100): Array<{ scope: Scope; plan: ExecPlan }> {
    const rows = this.db
      .prepare<[number], PlanRow & { household_id: string; member_id: string }>(
        `SELECT household_id, member_id, ${PLAN_COLS} FROM exec_plan WHERE status IN ('running','awaiting_evidence') LIMIT ?`,
      )
      .all(limit);
    const out: Array<{ scope: Scope; plan: ExecPlan }> = [];
    for (const r of rows) {
      const scope = { householdId: r.household_id, memberId: r.member_id };
      const plan = this.get(scope, r.id);
      if (plan) out.push({ scope, plan });
    }
    return out;
  }

  recent(scope: Scope, limit = 20): ExecPlan[] {
    const ids = this.db
      .prepare<[string, string, number], { id: string }>(
        'SELECT id FROM exec_plan WHERE household_id = ? AND member_id = ? ORDER BY updated_at DESC LIMIT ?',
      )
      .all(scope.householdId, scope.memberId, limit);
    return ids.map((r) => this.get(scope, r.id)).filter((p): p is ExecPlan => p !== undefined);
  }
}
