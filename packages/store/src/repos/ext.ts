import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

/*
 * R05 数据层（迁移 v16–v20）：引擎会话、放手档位、模型用量、剧本、执行权租约、提醒触发记录。
 * 只做读写，不含业务判断；业务在各自的包里。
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
// 引擎会话与熔断（v16）
// ===========================================================================

export class EngineSessionRepo {
  constructor(private readonly db: Db) {}

  get(conversationId: string, engineId: string): string | undefined {
    return this.db
      .prepare<
        [string, string],
        { engine_session: string }
      >('SELECT engine_session FROM engine_session WHERE conversation_id = ? AND engine_id = ?')
      .get(conversationId, engineId)?.engine_session;
  }

  set(conversationId: string, engineId: string, engineSession: string): void {
    this.db
      .prepare(
        `INSERT INTO engine_session (conversation_id, engine_id, engine_session, updated_at) VALUES (?, ?, ?, ?)
         ON CONFLICT(conversation_id, engine_id) DO UPDATE SET engine_session = excluded.engine_session, updated_at = excluded.updated_at`,
      )
      .run(conversationId, engineId, engineSession, nowIso());
  }

  clear(conversationId: string, engineId: string): void {
    this.db
      .prepare('DELETE FROM engine_session WHERE conversation_id = ? AND engine_id = ?')
      .run(conversationId, engineId);
  }
}

export interface EngineHealthRow {
  engineId: string;
  failures: number;
  fallbackUntil: string | null;
  lastError: string | null;
  updatedAt: string;
}

export class EngineHealthRepo {
  constructor(private readonly db: Db) {}

  get(engineId: string): EngineHealthRow | undefined {
    const r = this.db
      .prepare<
        [string],
        {
          engine_id: string;
          failures: number;
          fallback_until: string | null;
          last_error: string | null;
          updated_at: string;
        }
      >('SELECT * FROM engine_health WHERE engine_id = ?')
      .get(engineId);
    return r
      ? {
          engineId: r.engine_id,
          failures: r.failures,
          fallbackUntil: r.fallback_until,
          lastError: r.last_error,
          updatedAt: r.updated_at,
        }
      : undefined;
  }

  save(row: Omit<EngineHealthRow, 'updatedAt'>): void {
    this.db
      .prepare(
        `INSERT INTO engine_health (engine_id, failures, fallback_until, last_error, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(engine_id) DO UPDATE SET failures = excluded.failures, fallback_until = excluded.fallback_until,
           last_error = excluded.last_error, updated_at = excluded.updated_at`,
      )
      .run(row.engineId, row.failures, row.fallbackUntil, row.lastError, nowIso());
  }
}

// ===========================================================================
// 放手档位（v17）
// ===========================================================================

export interface AutonomyStat {
  category: string;
  streak: number;
  approvals: number;
  undos: number;
  proposedAt: string | null;
}

export class AutonomyRepo {
  constructor(private readonly db: Db) {}

  level(scope: Scope, category: string): number | undefined {
    return this.db
      .prepare<
        [string, string, string],
        { level: number }
      >('SELECT level FROM autonomy_level WHERE household_id = ? AND member_id = ? AND category = ?')
      .get(scope.householdId, scope.memberId, category)?.level;
  }

  levels(scope: Scope): Record<string, number> {
    const rows = this.db
      .prepare<
        [string, string],
        { category: string; level: number }
      >('SELECT category, level FROM autonomy_level WHERE household_id = ? AND member_id = ?')
      .all(scope.householdId, scope.memberId);
    return Object.fromEntries(rows.map((r) => [r.category, r.level]));
  }

  setLevel(scope: Scope, category: string, level: number): void {
    this.db
      .prepare(
        `INSERT INTO autonomy_level (household_id, member_id, category, level, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(household_id, member_id, category) DO UPDATE SET level = excluded.level, updated_at = excluded.updated_at`,
      )
      .run(scope.householdId, scope.memberId, category, level, nowIso());
  }

  stat(scope: Scope, category: string): AutonomyStat {
    const r = this.db
      .prepare<
        [string, string, string],
        { streak: number; approvals: number; undos: number; proposed_at: string | null }
      >('SELECT streak, approvals, undos, proposed_at FROM autonomy_stat WHERE household_id = ? AND member_id = ? AND category = ?')
      .get(scope.householdId, scope.memberId, category);
    return {
      category,
      streak: r?.streak ?? 0,
      approvals: r?.approvals ?? 0,
      undos: r?.undos ?? 0,
      proposedAt: r?.proposed_at ?? null,
    };
  }

  saveStat(scope: Scope, s: AutonomyStat): void {
    this.db
      .prepare(
        `INSERT INTO autonomy_stat (household_id, member_id, category, streak, approvals, undos, proposed_at, updated_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(household_id, member_id, category) DO UPDATE SET streak = excluded.streak, approvals = excluded.approvals,
           undos = excluded.undos, proposed_at = excluded.proposed_at, updated_at = excluded.updated_at`,
      )
      .run(scope.householdId, scope.memberId, s.category, s.streak, s.approvals, s.undos, s.proposedAt, nowIso());
  }
}

// ===========================================================================
// 模型用量与费用（v17）
// ===========================================================================

export interface ModelUsageInput {
  memberId?: string | null;
  turnId?: string | null;
  tier: string;
  model: string;
  promptTokens: number;
  outputTokens: number;
  costCny: number;
}

export class ModelUsageRepo {
  constructor(private readonly db: Db) {}

  record(householdId: string, u: ModelUsageInput, at = nowIso()): string {
    const id = newId('mu');
    this.db
      .prepare(
        `INSERT INTO model_usage (id, household_id, member_id, turn_id, tier, model, prompt_tokens, output_tokens, cost_cny, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(id, householdId, u.memberId ?? null, u.turnId ?? null, u.tier, u.model, u.promptTokens, u.outputTokens, u.costCny, at);
    return id;
  }

  /** 某个月（UTC 月份 YYYY-MM）的合计与分档明细。 */
  month(householdId: string, ym: string): {
    totalCny: number;
    promptTokens: number;
    outputTokens: number;
    byTier: Array<{ tier: string; costCny: number; calls: number }>;
    byModel: Array<{ model: string; costCny: number; calls: number }>;
  } {
    const from = `${ym}-01T00:00:00.000Z`;
    const [y, m] = ym.split('-').map(Number) as [number, number];
    const to = new Date(Date.UTC(y, m, 1)).toISOString();
    const total = this.db
      .prepare<
        [string, string, string],
        { c: number | null; p: number | null; o: number | null }
      >('SELECT SUM(cost_cny) c, SUM(prompt_tokens) p, SUM(output_tokens) o FROM model_usage WHERE household_id = ? AND created_at >= ? AND created_at < ?')
      .get(householdId, from, to);
    const byTier = this.db
      .prepare<
        [string, string, string],
        { tier: string; c: number; n: number }
      >('SELECT tier, SUM(cost_cny) c, COUNT(*) n FROM model_usage WHERE household_id = ? AND created_at >= ? AND created_at < ? GROUP BY tier ORDER BY c DESC')
      .all(householdId, from, to);
    const byModel = this.db
      .prepare<
        [string, string, string],
        { model: string; c: number; n: number }
      >('SELECT model, SUM(cost_cny) c, COUNT(*) n FROM model_usage WHERE household_id = ? AND created_at >= ? AND created_at < ? GROUP BY model ORDER BY c DESC')
      .all(householdId, from, to);
    return {
      totalCny: total?.c ?? 0,
      promptTokens: total?.p ?? 0,
      outputTokens: total?.o ?? 0,
      byTier: byTier.map((r) => ({ tier: r.tier, costCny: r.c, calls: r.n })),
      byModel: byModel.map((r) => ({ model: r.model, costCny: r.c, calls: r.n })),
    };
  }
}

// ===========================================================================
// 剧本运行与草稿（v18）
// ===========================================================================

export interface PlaybookRunRow {
  id: string;
  playbookId: string;
  matterId: string | null;
  status: 'running' | 'waiting' | 'done' | 'failed' | 'cancelled';
  stepIndex: number;
  inputs: Record<string, unknown>;
  asked: string[];
  createdAt: string;
  updatedAt: string;
}

interface RunRaw {
  id: string;
  playbook_id: string;
  matter_id: string | null;
  status: PlaybookRunRow['status'];
  step_index: number;
  inputs_json: string;
  asked_json: string;
  created_at: string;
  updated_at: string;
}

const toRun = (r: RunRaw): PlaybookRunRow => ({
  id: r.id,
  playbookId: r.playbook_id,
  matterId: r.matter_id,
  status: r.status,
  stepIndex: r.step_index,
  inputs: parse(r.inputs_json, {}),
  asked: parse(r.asked_json, []),
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

export interface PlaybookDraft {
  id: string;
  kind: string;
  yaml: string;
  status: 'proposed' | 'approved' | 'rejected';
  decisionId: string | null;
  createdAt: string;
}

export class PlaybookRepo {
  constructor(private readonly db: Db) {}

  createRun(scope: Scope, input: { playbookId: string; matterId?: string | null; inputs?: Record<string, unknown> }): PlaybookRunRow {
    const now = nowIso();
    const id = newId('pbr');
    this.db
      .prepare(
        `INSERT INTO playbook_run (id, household_id, member_id, playbook_id, matter_id, status, step_index, inputs_json, asked_json, created_at, updated_at)
         VALUES (?, ?, ?, ?, ?, 'running', 0, ?, '[]', ?, ?)`,
      )
      .run(id, scope.householdId, scope.memberId, input.playbookId, input.matterId ?? null, JSON.stringify(input.inputs ?? {}), now, now);
    const run = this.getRun(id);
    if (!run) throw new Error('playbook_run 写入后读取失败');
    return run;
  }

  getRun(id: string): PlaybookRunRow | undefined {
    const r = this.db.prepare<[string], RunRaw>('SELECT * FROM playbook_run WHERE id = ?').get(id);
    return r ? toRun(r) : undefined;
  }

  runForMatter(scope: Scope, matterId: string): PlaybookRunRow | undefined {
    const r = this.db
      .prepare<
        [string, string],
        RunRaw
      >(`SELECT * FROM playbook_run WHERE household_id = ? AND matter_id = ? AND status IN ('running','waiting') ORDER BY created_at DESC LIMIT 1`)
      .get(scope.householdId, matterId);
    return r ? toRun(r) : undefined;
  }

  activeRuns(scope: Scope): PlaybookRunRow[] {
    return this.db
      .prepare<
        [string, string],
        RunRaw
      >(`SELECT * FROM playbook_run WHERE household_id = ? AND member_id = ? AND status IN ('running','waiting') ORDER BY updated_at`)
      .all(scope.householdId, scope.memberId)
      .map(toRun);
  }

  saveRun(run: PlaybookRunRow): void {
    this.db
      .prepare(
        `UPDATE playbook_run SET status = ?, step_index = ?, inputs_json = ?, asked_json = ?, matter_id = ?, updated_at = ? WHERE id = ?`,
      )
      .run(run.status, run.stepIndex, JSON.stringify(run.inputs), JSON.stringify(run.asked), run.matterId, nowIso(), run.id);
  }

  /** 同类事务（matter.kind）最近出现的次数，用于"第 3 次出现时起草剧本"。 */
  countMattersOfKind(scope: Scope, kind: string): number {
    return (
      this.db
        .prepare<[string, string], { n: number }>('SELECT COUNT(*) n FROM matter WHERE household_id = ? AND kind = ?')
        .get(scope.householdId, kind)?.n ?? 0
    );
  }

  proposeDraft(householdId: string, kind: string, yaml: string): PlaybookDraft | undefined {
    const id = newId('pbd');
    const r = this.db
      .prepare(
        `INSERT OR IGNORE INTO playbook_draft (id, household_id, kind, yaml, status, created_at) VALUES (?, ?, ?, ?, 'proposed', ?)`,
      )
      .run(id, householdId, kind, yaml, nowIso());
    return r.changes > 0 ? this.draft(id) : undefined;
  }

  draft(id: string): PlaybookDraft | undefined {
    const r = this.db
      .prepare<
        [string],
        { id: string; kind: string; yaml: string; status: PlaybookDraft['status']; decision_id: string | null; created_at: string }
      >('SELECT * FROM playbook_draft WHERE id = ?')
      .get(id);
    return r ? { id: r.id, kind: r.kind, yaml: r.yaml, status: r.status, decisionId: r.decision_id, createdAt: r.created_at } : undefined;
  }

  drafts(householdId: string, status?: PlaybookDraft['status']): PlaybookDraft[] {
    const rows = this.db
      .prepare<
        [string],
        { id: string; kind: string; yaml: string; status: PlaybookDraft['status']; decision_id: string | null; created_at: string }
      >('SELECT * FROM playbook_draft WHERE household_id = ? ORDER BY created_at DESC')
      .all(householdId);
    return rows
      .filter((r) => !status || r.status === status)
      .map((r) => ({ id: r.id, kind: r.kind, yaml: r.yaml, status: r.status, decisionId: r.decision_id, createdAt: r.created_at }));
  }

  decideDraft(id: string, status: 'approved' | 'rejected', decisionId?: string): void {
    this.db
      .prepare('UPDATE playbook_draft SET status = ?, decision_id = COALESCE(?, decision_id) WHERE id = ?')
      .run(status, decisionId ?? null, id);
  }
}

// ===========================================================================
// 执行权租约与提醒触发（v20）
// ===========================================================================

export class LeaseRepo {
  constructor(private readonly db: Db) {}

  get(name: string): { holder: string; expiresAt: string } | undefined {
    const r = this.db
      .prepare<[string], { holder: string; expires_at: string }>('SELECT holder, expires_at FROM executor_lease WHERE name = ?')
      .get(name);
    return r ? { holder: r.holder, expiresAt: r.expires_at } : undefined;
  }

  /**
   * 尝试获取或续约。仅当：当前无租约、租约已过期、或持有者就是自己时成功。
   * 整个判断在一条语句里完成，避免两个节点同时抢到。
   */
  acquire(name: string, holder: string, ttlMs: number, now = new Date()): boolean {
    const expires = new Date(now.getTime() + ttlMs).toISOString();
    const nowS = now.toISOString();
    const r = this.db
      .prepare(
        `INSERT INTO executor_lease (name, holder, expires_at, updated_at) VALUES (?, ?, ?, ?)
         ON CONFLICT(name) DO UPDATE SET holder = excluded.holder, expires_at = excluded.expires_at, updated_at = excluded.updated_at
         WHERE executor_lease.holder = excluded.holder OR executor_lease.expires_at <= ?`,
      )
      .run(name, holder, expires, nowS, nowS);
    return r.changes > 0;
  }

  release(name: string, holder: string): void {
    this.db.prepare('DELETE FROM executor_lease WHERE name = ? AND holder = ?').run(name, holder);
  }
}

export type FireSource = 'mirror' | 'server' | 'backfill';

export class ReminderFireRepo {
  constructor(private readonly db: Db) {}

  /** 记录一次触发；同一 key 只记第一次（镜像和服务端去重）。返回是否为首次。 */
  record(scope: Scope, key: string, dueAt: string, source: FireSource, firedAt = nowIso()): boolean {
    return (
      this.db
        .prepare(
          'INSERT OR IGNORE INTO reminder_fire (key, household_id, member_id, due_at, source, fired_at) VALUES (?, ?, ?, ?, ?, ?)',
        )
        .run(key, scope.householdId, scope.memberId, dueAt, source, firedAt).changes > 0
    );
  }

  has(key: string): boolean {
    return !!this.db.prepare('SELECT 1 FROM reminder_fire WHERE key = ?').get(key);
  }

  recordMiss(scope: Scope, key: string, dueAt: string): void {
    this.db
      .prepare('INSERT INTO reminder_miss (id, household_id, member_id, key, due_at, detected_at) VALUES (?, ?, ?, ?, ?, ?)')
      .run(newId('rms'), scope.householdId, scope.memberId, key, dueAt, nowIso());
  }

  misses(scope: Scope, limit = 50): Array<{ key: string; dueAt: string; detectedAt: string }> {
    return this.db
      .prepare<
        [string, string, number],
        { key: string; due_at: string; detected_at: string }
      >('SELECT key, due_at, detected_at FROM reminder_miss WHERE household_id = ? AND member_id = ? ORDER BY detected_at DESC LIMIT ?')
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => ({ key: r.key, dueAt: r.due_at, detectedAt: r.detected_at }));
  }

  recentFires(scope: Scope, limit = 50): Array<{ key: string; dueAt: string; source: FireSource; firedAt: string }> {
    return this.db
      .prepare<
        [string, string, number],
        { key: string; due_at: string; source: FireSource; fired_at: string }
      >('SELECT key, due_at, source, fired_at FROM reminder_fire WHERE household_id = ? AND member_id = ? ORDER BY fired_at DESC LIMIT ?')
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => ({ key: r.key, dueAt: r.due_at, source: r.source, firedAt: r.fired_at }));
  }
}
