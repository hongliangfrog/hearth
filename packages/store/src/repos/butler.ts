import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import { storeEvents } from '../events.js';
import type { Scope } from './memories.js';

/**
 * 截止节点有变化（R08 P6）：通知该成员的手机立刻对齐本机镜像闹钟，
 * 不等 15 分钟的周期同步。实时通道 1 秒内合并同类事件，连发多次也只拉一次。
 */
const deadlinesChanged = (scope: Scope) =>
  storeEvents.publish({
    type: 'reminders',
    householdId: scope.householdId,
    memberId: scope.memberId,
  });

// ===========================================================================
// 信号
// ===========================================================================

export interface SignalInput {
  deviceTokenId: string;
  source: 'sms' | 'notification' | 'share' | 'manual';
  sourceId: string;
  sender?: string;
  title?: string;
  text: string;
  kind: string;
  fields: Record<string, unknown>;
  receivedAt: string;
}

export interface StoredSignal extends SignalInput {
  id: string;
  matterId: string | null;
}

/** 原文保留天数：之后由清理任务删除，只保留抽取出的事务与账目。 */
const SIGNAL_TTL_DAYS = 30;

export class SignalRepo {
  constructor(private readonly db: Db) {}

  /** 插入信号；同一设备的同一来源 ID 只记一次（幂等）。返回 undefined 表示重复。 */
  insert(scope: Scope, input: SignalInput): StoredSignal | undefined {
    const now = new Date();
    const id = newId('sig');
    const r = this.db
      .prepare(
        `INSERT OR IGNORE INTO signal (id, household_id, owner_member_id, device_token_id, source, source_id, sender, title, text, kind, fields_json, received_at, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        input.deviceTokenId,
        input.source,
        input.sourceId,
        input.sender ?? null,
        input.title ?? null,
        input.text,
        input.kind,
        JSON.stringify(input.fields),
        input.receivedAt,
        now.toISOString(),
        new Date(now.getTime() + SIGNAL_TTL_DAYS * 86_400_000).toISOString(),
      );
    return r.changes > 0 ? { ...input, id, matterId: null } : undefined;
  }

  linkMatter(signalId: string, matterId: string): void {
    this.db.prepare('UPDATE signal SET matter_id = ? WHERE id = ?').run(matterId, signalId);
  }

  purgeExpired(now = new Date()): number {
    return this.db.prepare('DELETE FROM signal WHERE expires_at <= ?').run(now.toISOString())
      .changes;
  }

  recent(
    scope: Scope,
    limit = 20,
  ): Array<{ id: string; kind: string; text: string; receivedAt: string }> {
    return this.db
      .prepare<
        [string, string, number],
        { id: string; kind: string; text: string; received_at: string }
      >(
        'SELECT id, kind, text, received_at FROM signal WHERE household_id = ? AND owner_member_id = ? ORDER BY received_at DESC LIMIT ?',
      )
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => ({ id: r.id, kind: r.kind, text: r.text, receivedAt: r.received_at }));
  }
}

// ===========================================================================
// 事务
// ===========================================================================

export type MatterStatus = 'open' | 'done' | 'dismissed';

export interface Matter {
  id: string;
  ownerMemberId: string;
  kind: string;
  title: string;
  detail: string | null;
  status: MatterStatus;
  dueAt: string | null;
  fields: Record<string, unknown>;
  dedupeKey: string | null;
  source: string;
  createdAt: string;
  updatedAt: string;
  closedAt: string | null;
  // ---- 一本账（迁移 v13，docs/TAKEOVER.md 3.1）----
  /** 谁在办：'steward' 或成员 ID；null 表示主人自己 */
  assignee: string | null;
  phase: MatterPhase;
  nextAction: string | null;
  nextAt: string | null;
  waitingOn: string | null;
  /** 硬截止：过了就出事的时间（与 dueAt 的区别见 TAKEOVER.md 3.1） */
  deadlineAt: string | null;
  playbookId: string | null;
  planId: string | null;
  level: string | null;
}

/** 进行中 / 等你决定 / 等外部 / 已暂停（只在 status='open' 时有意义） */
export type MatterPhase = 'active' | 'decide' | 'waiting' | 'paused';
export const MATTER_PHASES: readonly MatterPhase[] = ['active', 'decide', 'waiting', 'paused'];

/** 可由推进类操作修改的账本字段；undefined 表示不改，null 表示清空。 */
export interface MatterLedgerPatch {
  assignee?: string | null;
  phase?: MatterPhase;
  nextAction?: string | null;
  nextAt?: string | null;
  waitingOn?: string | null;
  deadlineAt?: string | null;
  playbookId?: string | null;
  planId?: string | null;
  level?: string | null;
}

export interface MatterEvent {
  id: string;
  matterId: string;
  actor: string;
  kind: string;
  summary: string;
  data: Record<string, unknown>;
  createdAt: string;
}

/** 截止兜底的提醒节点 */
export type DeadlineStage = '7d' | '3d' | '1d' | 'due';

interface MatterRow {
  id: string;
  owner_member_id: string;
  kind: string;
  title: string;
  detail: string | null;
  status: MatterStatus;
  due_at: string | null;
  fields_json: string;
  dedupe_key: string | null;
  source: string;
  created_at: string;
  updated_at: string;
  closed_at: string | null;
  assignee: string | null;
  phase: MatterPhase | null;
  next_action: string | null;
  next_at: string | null;
  waiting_on: string | null;
  deadline_at: string | null;
  playbook_id: string | null;
  plan_id: string | null;
  level: string | null;
}

const toMatter = (r: MatterRow): Matter => ({
  id: r.id,
  ownerMemberId: r.owner_member_id,
  kind: r.kind,
  title: r.title,
  detail: r.detail,
  status: r.status,
  dueAt: r.due_at,
  fields: JSON.parse(r.fields_json) as Record<string, unknown>,
  dedupeKey: r.dedupe_key,
  source: r.source,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
  closedAt: r.closed_at,
  assignee: r.assignee ?? null,
  phase: r.phase ?? 'active',
  nextAction: r.next_action ?? null,
  nextAt: r.next_at ?? null,
  waitingOn: r.waiting_on ?? null,
  deadlineAt: r.deadline_at ?? null,
  playbookId: r.playbook_id ?? null,
  planId: r.plan_id ?? null,
  level: r.level ?? null,
});

/** INSERT 使用的基础列（账本列走默认值或后续 patchLedger） */
const MATTER_BASE_COLS =
  'id, owner_member_id, kind, title, detail, status, due_at, fields_json, dedupe_key, source, created_at, updated_at, closed_at';
const MATTER_COLS = `${MATTER_BASE_COLS}, assignee, phase, next_action, next_at, waiting_on, deadline_at, playbook_id, plan_id, level`;

const LEDGER_COLUMNS: Record<keyof MatterLedgerPatch, string> = {
  assignee: 'assignee',
  phase: 'phase',
  nextAction: 'next_action',
  nextAt: 'next_at',
  waitingOn: 'waiting_on',
  deadlineAt: 'deadline_at',
  playbookId: 'playbook_id',
  planId: 'plan_id',
  level: 'level',
};

export interface MatterUpsert {
  kind: string;
  title: string;
  detail?: string | null;
  dueAt?: string | null;
  fields: Record<string, unknown>;
  dedupeKey?: string;
  source?: string;
  /** 为 true 时直接结案（例如快递已签收） */
  close?: boolean;
  /** 新建时写入的账本字段（合并已有事务时只补空字段，不覆盖主人或管家已设定的值） */
  ledger?: MatterLedgerPatch;
}

export class MatterRepo {
  constructor(private readonly db: Db) {}

  get(scope: Scope, id: string): Matter | undefined {
    const row = this.db
      .prepare<
        [string, string, string],
        MatterRow
      >(`SELECT ${MATTER_COLS} FROM matter WHERE id = ? AND household_id = ? AND owner_member_id = ?`)
      .get(id, scope.householdId, scope.memberId);
    return row ? toMatter(row) : undefined;
  }

  findByDedupe(scope: Scope, key: string): Matter | undefined {
    const row = this.db
      .prepare<
        [string, string, string],
        MatterRow
      >(`SELECT ${MATTER_COLS} FROM matter WHERE household_id = ? AND owner_member_id = ? AND dedupe_key = ?`)
      .get(scope.householdId, scope.memberId, key);
    return row ? toMatter(row) : undefined;
  }

  /**
   * 新建或合并：有相同 dedupeKey 时更新已有事务（字段合并，新值覆盖旧值；已关闭的不会被重新打开，除非 close=false 且原状态为 open）。
   * 返回 { matter, created, changed }。
   */
  upsert(
    scope: Scope,
    input: MatterUpsert,
  ): { matter: Matter; created: boolean; changed: boolean } {
    return this.db.transaction(() => {
      const now = nowIso();
      const existing = input.dedupeKey ? this.findByDedupe(scope, input.dedupeKey) : undefined;
      if (existing) {
        const fields = { ...existing.fields, ...stripUndefined(input.fields) };
        const closing = input.close === true && existing.status === 'open';
        const next: Matter = {
          ...existing,
          title: input.title || existing.title,
          detail: input.detail ?? existing.detail,
          dueAt: input.dueAt ?? existing.dueAt,
          fields,
          status: closing ? 'done' : existing.status,
          closedAt: closing ? now : existing.closedAt,
          updatedAt: now,
        };
        const changed =
          closing ||
          next.title !== existing.title ||
          next.detail !== existing.detail ||
          next.dueAt !== existing.dueAt ||
          JSON.stringify(fields) !== JSON.stringify(existing.fields);
        if (changed) {
          this.db
            .prepare(
              'UPDATE matter SET title = ?, detail = ?, due_at = ?, fields_json = ?, status = ?, closed_at = ?, updated_at = ? WHERE id = ?',
            )
            .run(
              next.title,
              next.detail,
              next.dueAt,
              JSON.stringify(fields),
              next.status,
              next.closedAt,
              now,
              existing.id,
            );
        }
        // 账本字段只补空值：不覆盖主人或管家已经设定的负责人、截止等
        const fill: MatterLedgerPatch = {};
        for (const [key, value] of Object.entries(input.ledger ?? {}) as Array<
          [keyof MatterLedgerPatch, unknown]
        >) {
          if (value === undefined || value === null) continue;
          if (key === 'phase') continue; // 阶段由推进操作决定，合并信号不改
          if (existing[key] === null) (fill as Record<string, unknown>)[key] = value;
        }
        if (Object.keys(fill).length > 0) {
          const patched = this.patchLedger(scope, existing.id, fill);
          if (patched) return { matter: patched, created: false, changed: true };
        }
        return { matter: changed ? next : existing, created: false, changed };
      }
      const matter: Matter = {
        id: newId('mat'),
        ownerMemberId: scope.memberId,
        kind: input.kind,
        title: input.title,
        detail: input.detail ?? null,
        status: input.close ? 'done' : 'open',
        dueAt: input.dueAt ?? null,
        fields: stripUndefined(input.fields),
        dedupeKey: input.dedupeKey ?? null,
        source: input.source ?? 'signal',
        createdAt: now,
        updatedAt: now,
        closedAt: input.close ? now : null,
        assignee: null,
        phase: 'active',
        nextAction: null,
        nextAt: null,
        waitingOn: null,
        deadlineAt: null,
        playbookId: null,
        planId: null,
        level: null,
      };
      this.db
        .prepare(
          `INSERT INTO matter (${MATTER_BASE_COLS.replace('owner_member_id', 'household_id, owner_member_id')})
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        )
        .run(
          matter.id,
          scope.householdId,
          matter.ownerMemberId,
          matter.kind,
          matter.title,
          matter.detail,
          matter.status,
          matter.dueAt,
          JSON.stringify(matter.fields),
          matter.dedupeKey,
          matter.source,
          now,
          now,
          matter.closedAt,
        );
      if (input.ledger && Object.keys(input.ledger).length > 0) {
        return {
          matter: this.patchLedger(scope, matter.id, input.ledger) ?? matter,
          created: true,
          changed: true,
        };
      }
      return { matter, created: true, changed: true };
    })();
  }

  /**
   * 修改账本字段（负责人、阶段、下一步、截止……）。只改传入的字段。
   * 返回修改后的事务；事务不存在或不属于该成员时返回 undefined。
   */
  patchLedger(scope: Scope, id: string, patch: MatterLedgerPatch): Matter | undefined {
    const sets: string[] = [];
    const params: Record<string, unknown> = {
      id,
      householdId: scope.householdId,
      memberId: scope.memberId,
    };
    for (const [key, column] of Object.entries(LEDGER_COLUMNS) as Array<
      [keyof MatterLedgerPatch, string]
    >) {
      const value = patch[key];
      if (value === undefined) continue;
      if (key === 'phase' && !MATTER_PHASES.includes(value as MatterPhase)) {
        throw new Error(`未知的事务阶段：${String(value)}`);
      }
      sets.push(`${column} = @${key}`);
      params[key] = value;
    }
    if (sets.length === 0) return this.get(scope, id);
    params['now'] = nowIso();
    const r = this.db
      .prepare(
        `UPDATE matter SET ${sets.join(', ')}, updated_at = @now
         WHERE id = @id AND household_id = @householdId AND owner_member_id = @memberId`,
      )
      .run(params);
    if (r.changes > 0 && patch.deadlineAt !== undefined) deadlinesChanged(scope);
    return r.changes > 0 ? this.get(scope, id) : undefined;
  }

  /** 记一次推进（谁、做了什么）。 */
  addEvent(
    scope: Scope,
    matterId: string,
    event: { actor: string; kind: string; summary: string; data?: Record<string, unknown> },
  ): MatterEvent {
    const e: MatterEvent = {
      id: newId('mev'),
      matterId,
      actor: event.actor,
      kind: event.kind,
      summary: event.summary,
      data: event.data ?? {},
      createdAt: nowIso(),
    };
    this.db
      .prepare(
        `INSERT INTO matter_event (id, household_id, matter_id, actor, kind, summary, data_json, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        e.id,
        scope.householdId,
        matterId,
        e.actor,
        e.kind,
        e.summary,
        JSON.stringify(e.data),
        e.createdAt,
      );
    return e;
  }

  /** 事务的推进记录，最新在后。 */
  events(scope: Scope, matterId: string, limit = 50): MatterEvent[] {
    return this.db
      .prepare<
        [string, string, number],
        {
          id: string;
          matter_id: string;
          actor: string;
          kind: string;
          summary: string;
          data_json: string;
          created_at: string;
        }
      >(
        `SELECT id, matter_id, actor, kind, summary, data_json, created_at FROM (
           SELECT rowid AS seq, * FROM matter_event WHERE matter_id = ? AND household_id = ? ORDER BY created_at DESC, rowid DESC LIMIT ?
         ) ORDER BY created_at, seq`,
      )
      .all(matterId, scope.householdId, limit)
      .map((r) => ({
        id: r.id,
        matterId: r.matter_id,
        actor: r.actor,
        kind: r.kind,
        summary: r.summary,
        data: JSON.parse(r.data_json) as Record<string, unknown>,
        createdAt: r.created_at,
      }));
  }

  /** 按阶段列出进行中的事务（今天页“等你决定”“管家在办”）。 */
  listByPhase(scope: Scope, phase: MatterPhase, limit = 50): Matter[] {
    return this.db
      .prepare<[string, string, string, number], MatterRow>(
        `SELECT ${MATTER_COLS} FROM matter
         WHERE household_id = ? AND owner_member_id = ? AND status = 'open' AND phase = ?
         ORDER BY CASE WHEN deadline_at IS NULL THEN 1 ELSE 0 END, deadline_at,
                  CASE WHEN due_at IS NULL THEN 1 ELSE 0 END, due_at, updated_at DESC
         LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, phase, limit)
      .map(toMatter);
  }

  /** 所有成员中下一步已到点的进行中事务（工作循环优先处理）。 */
  dueForNext(now: string, limit = 50): Array<Matter & { householdId: string }> {
    return this.db
      .prepare<[string, number], MatterRow & { household_id: string }>(
        `SELECT household_id, ${MATTER_COLS} FROM matter
         WHERE status = 'open' AND phase != 'paused' AND next_at IS NOT NULL AND next_at <= ?
         ORDER BY next_at LIMIT ?`,
      )
      .all(now, limit)
      .map((r) => ({ ...toMatter(r), householdId: r.household_id }));
  }

  /** 所有成员中有截止、且截止在 until 之前的进行中事务（截止兜底扫描）。 */
  withDeadlineBefore(until: string): Array<Matter & { householdId: string }> {
    return this.db
      .prepare<[string], MatterRow & { household_id: string }>(
        `SELECT household_id, ${MATTER_COLS} FROM matter
         WHERE status = 'open' AND deadline_at IS NOT NULL AND deadline_at <= ?
         ORDER BY deadline_at`,
      )
      .all(until)
      .map((r) => ({ ...toMatter(r), householdId: r.household_id }));
  }

  /**
   * 记录截止节点已提醒。返回 true 表示本次首次记录（应当发送），false 表示之前已发过。
   * 用 INSERT OR IGNORE 保证同一节点只推一次，即使多个调度循环并发。
   */
  hasDeadlineAlert(matterId: string, stage: DeadlineStage): boolean {
    return (
      this.db
        .prepare<
          [string, string],
          { n: number }
        >('SELECT COUNT(*) AS n FROM deadline_alert WHERE matter_id = ? AND stage = ?')
        .get(matterId, stage)?.n === 1
    );
  }

  markDeadlineAlert(matterId: string, stage: DeadlineStage, at = nowIso()): boolean {
    return (
      this.db
        .prepare(
          'INSERT OR IGNORE INTO deadline_alert (matter_id, stage, sent_at) VALUES (?, ?, ?)',
        )
        .run(matterId, stage, at).changes > 0
    );
  }

  list(
    scope: Scope,
    filter: { status?: MatterStatus | 'all'; kind?: string; limit?: number } = {},
  ): Matter[] {
    const where = ['household_id = @householdId', 'owner_member_id = @memberId'];
    const params: Record<string, unknown> = { ...scope, limit: filter.limit ?? 100 };
    if ((filter.status ?? 'open') !== 'all') {
      where.push('status = @status');
      params['status'] = filter.status ?? 'open';
    }
    if (filter.kind) {
      where.push('kind = @kind');
      params['kind'] = filter.kind;
    }
    return this.db
      .prepare<Record<string, unknown>, MatterRow>(
        // 有期限的按期限排，没期限的按更新时间排在后面
        `SELECT ${MATTER_COLS} FROM matter WHERE ${where.join(' AND ')}
         ORDER BY CASE WHEN due_at IS NULL THEN 1 ELSE 0 END, due_at, updated_at DESC LIMIT @limit`,
      )
      .all(params)
      .map(toMatter);
  }

  setStatus(scope: Scope, id: string, status: MatterStatus): Matter | undefined {
    const now = nowIso();
    // 结案后“下一步”不再有意义；重新打开时由推进操作重新规划
    const clear = status === 'open' ? '' : ', next_action = NULL, next_at = NULL';
    const r = this.db
      .prepare(
        `UPDATE matter SET status = ?, closed_at = ?, updated_at = ?${clear}
         WHERE id = ? AND household_id = ? AND owner_member_id = ?`,
      )
      .run(status, status === 'open' ? null : now, now, id, scope.householdId, scope.memberId);
    if (r.changes === 0) return undefined;
    const matter = this.get(scope, id);
    // 带截止的事务结案或重开：镜像里的截止节点要撤掉或补上
    if (matter?.deadlineAt) deadlinesChanged(scope);
    return matter;
  }

  /** 所有成员中仍进行中的事务（供主动引擎扫描）。 */
  allOpen(): Array<Matter & { householdId: string }> {
    return this.db
      .prepare<[], MatterRow & { household_id: string }>(
        `SELECT household_id, ${MATTER_COLS} FROM matter WHERE status = 'open'`,
      )
      .all()
      .map((r) => ({ ...toMatter(r), householdId: r.household_id }));
  }

  /** 自某时刻起有变化的事务（手机离线缓存增量同步；含已结案的，手机据此剔除缓存）。 */
  updatedSince(scope: Scope, since: string, limit = 500): Matter[] {
    return this.db
      .prepare<[string, string, string, number], MatterRow>(
        `SELECT ${MATTER_COLS} FROM matter
         WHERE household_id = ? AND owner_member_id = ? AND updated_at > ?
         ORDER BY updated_at DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, since, limit)
      .map(toMatter);
  }

  /**
   * 指定负责人名下进行中的事务（管家工作循环据此认领自己该推进的事）。
   * 有硬截止的排最前，其次到点的下一步，最后按创建时间。
   */
  claimedBy(scope: Scope, assignee: string, limit = 20): Matter[] {
    return this.db
      .prepare<[string, string, string, number], MatterRow>(
        `SELECT ${MATTER_COLS} FROM matter
         WHERE household_id = ? AND owner_member_id = ? AND status = 'open'
           AND assignee = ? AND phase != 'paused'
         ORDER BY CASE WHEN deadline_at IS NULL THEN 1 ELSE 0 END, deadline_at,
                  CASE WHEN next_at IS NULL THEN 1 ELSE 0 END, next_at, created_at
         LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, assignee, limit)
      .map(toMatter);
  }
}

function stripUndefined(o: Record<string, unknown>): Record<string, unknown> {
  return Object.fromEntries(
    Object.entries(o).filter(([, v]) => v !== undefined && v !== null && v !== ''),
  );
}

// ===========================================================================
// 主动推送
// ===========================================================================

export type NudgeTier = 'now' | 'moment' | 'digest' | 'log';
export type NudgeStatus = 'pending' | 'delivered' | 'dismissed' | 'acted' | 'expired';

export interface NudgeAction {
  type: string;
  label: string;
  [key: string]: unknown;
}

export interface Nudge {
  id: string;
  ownerMemberId: string;
  matterId: string | null;
  goalId: string | null;
  category: string;
  tier: NudgeTier;
  title: string;
  body: string;
  actions: NudgeAction[];
  status: NudgeStatus;
  notBefore: string;
  expiresAt: string | null;
  deliveredAt: string | null;
  attempt: number;
  createdAt: string;
}

interface NudgeRow {
  id: string;
  household_id: string;
  owner_member_id: string;
  matter_id: string | null;
  goal_id: string | null;
  category: string;
  tier: NudgeTier;
  title: string;
  body: string;
  actions_json: string;
  status: NudgeStatus;
  not_before: string;
  expires_at: string | null;
  delivered_at: string | null;
  attempt: number;
  created_at: string;
}

const toNudge = (r: NudgeRow): Nudge => ({
  id: r.id,
  ownerMemberId: r.owner_member_id,
  matterId: r.matter_id,
  goalId: r.goal_id,
  category: r.category,
  tier: r.tier,
  title: r.title,
  body: r.body,
  actions: JSON.parse(r.actions_json) as NudgeAction[],
  status: r.status,
  notBefore: r.not_before,
  expiresAt: r.expires_at,
  deliveredAt: r.delivered_at,
  attempt: r.attempt,
  createdAt: r.created_at,
});

export interface NudgeInput {
  matterId: string | null;
  /** 所属目标（最高层级的关联目标） */
  goalId?: string;
  /** 与事务无关的推送用它去重（例如 payment.large:<signalId>） */
  dedupeKey?: string;
  category: string;
  tier: NudgeTier;
  title: string;
  body: string;
  actions: NudgeAction[];
  notBefore: Date;
  expiresAt?: Date;
  attempt: number;
}

export class NudgeRepo {
  constructor(private readonly db: Db) {}

  /** 同一事务、同一类别、同一次序只生成一次（幂等）。 */
  create(scope: Scope, input: NudgeInput): Nudge | undefined {
    const id = newId('ndg');
    const r = this.db
      .prepare(
        `INSERT OR IGNORE INTO nudge (id, household_id, owner_member_id, matter_id, goal_id, dedupe_key, category, tier, title, body, actions_json, not_before, expires_at, attempt, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        input.matterId,
        input.goalId ?? null,
        input.dedupeKey ?? null,
        input.category,
        input.tier,
        input.title,
        input.body,
        JSON.stringify(input.actions),
        input.notBefore.toISOString(),
        input.expiresAt?.toISOString() ?? null,
        input.attempt,
        nowIso(),
      );
    return r.changes > 0 ? this.get(scope.householdId, id) : undefined;
  }

  get(householdId: string, id: string): Nudge | undefined {
    const row = this.db
      .prepare<[string, string], NudgeRow>('SELECT * FROM nudge WHERE id = ? AND household_id = ?')
      .get(id, householdId);
    return row ? toNudge(row) : undefined;
  }

  /** 到了投放时间、还未投放的（跨成员，供投放器使用）。 */
  due(now: Date): Array<Nudge & { householdId: string }> {
    return this.db
      .prepare<[string, string], NudgeRow>(
        `SELECT * FROM nudge WHERE status = 'pending' AND not_before <= ? AND (expires_at IS NULL OR expires_at > ?) ORDER BY not_before`,
      )
      .all(now.toISOString(), now.toISOString())
      .map((r) => ({ ...toNudge(r), householdId: r.household_id }));
  }

  /** at：投放时刻。由调用方传入（与主动引擎使用同一时钟），保证“当天已推送条数”统计一致。 */
  markDelivered(id: string, at: Date = new Date()): void {
    this.db
      .prepare("UPDATE nudge SET status = 'delivered', delivered_at = ? WHERE id = ?")
      .run(at.toISOString(), id);
  }

  setStatus(scope: Scope, id: string, status: NudgeStatus): boolean {
    return (
      this.db
        .prepare(
          'UPDATE nudge SET status = ? WHERE id = ? AND household_id = ? AND owner_member_id = ?',
        )
        .run(status, id, scope.householdId, scope.memberId).changes > 0
    );
  }

  /**
   * 稍后提醒：把推送改回待投放，并推迟到指定时间（已投放的也可以，会再推一次）。
   * 过期时间早于新时间时一并顺延，避免推迟后直接过期。
   */
  snooze(scope: Scope, id: string, until: Date): Nudge | undefined {
    const n = this.get(scope.householdId, id);
    if (!n || n.ownerMemberId !== scope.memberId) return undefined;
    const expires =
      n.expiresAt && new Date(n.expiresAt).getTime() <= until.getTime()
        ? new Date(until.getTime() + 12 * 3_600_000).toISOString()
        : n.expiresAt;
    this.db
      .prepare(
        "UPDATE nudge SET status = 'pending', delivered_at = NULL, not_before = ?, expires_at = ? WHERE id = ?",
      )
      .run(until.toISOString(), expires, id);
    return this.get(scope.householdId, id);
  }

  /** 事务结案后，取消它尚未投放的推送。 */
  cancelForMatter(matterId: string): number {
    return this.db
      .prepare("UPDATE nudge SET status = 'expired' WHERE matter_id = ? AND status = 'pending'")
      .run(matterId).changes;
  }

  expireOld(now: Date): number {
    return this.db
      .prepare(
        "UPDATE nudge SET status = 'expired' WHERE status = 'pending' AND expires_at IS NOT NULL AND expires_at <= ?",
      )
      .run(now.toISOString()).changes;
  }

  /** 某成员自某时刻起主动投放（now/moment）的条数，用于每日上限。 */
  deliveredSince(scope: Scope, since: Date): number {
    const row = this.db
      .prepare<
        [string, string, string],
        { n: number }
      >("SELECT COUNT(*) AS n FROM nudge WHERE household_id = ? AND owner_member_id = ? AND delivered_at >= ? AND tier IN ('now','moment')")
      .get(scope.householdId, scope.memberId, since.toISOString());
    return row?.n ?? 0;
  }

  /** 某事务的某类别已经生成过几次。 */
  attempts(matterId: string, category: string): number {
    const row = this.db
      .prepare<
        [string, string],
        { n: number }
      >('SELECT COUNT(*) AS n FROM nudge WHERE matter_id = ? AND category = ?')
      .get(matterId, category);
    return row?.n ?? 0;
  }

  /** 今天页 / 简报展示用：尚未处理、且已到投放时间的推送。 */
  active(scope: Scope, now: Date, limit = 20): Nudge[] {
    return this.db
      .prepare<[string, string, string, string, number], NudgeRow>(
        `SELECT * FROM nudge WHERE household_id = ? AND owner_member_id = ? AND status IN ('pending','delivered')
         AND not_before <= ? AND (expires_at IS NULL OR expires_at > ?) ORDER BY not_before DESC LIMIT ?`,
      )
      .all(scope.householdId, scope.memberId, now.toISOString(), now.toISOString(), limit)
      .map(toNudge);
  }
}

// ===========================================================================
// 反馈
// ===========================================================================

export type Verdict = 'useful' | 'useless' | 'mute';

export class FeedbackRepo {
  constructor(private readonly db: Db) {}

  add(scope: Scope, input: { nudgeId?: string; category: string; verdict: Verdict }): void {
    this.db
      .prepare(
        'INSERT INTO feedback (id, household_id, owner_member_id, nudge_id, category, verdict, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)',
      )
      .run(
        newId('fb'),
        scope.householdId,
        scope.memberId,
        input.nudgeId ?? null,
        input.category,
        input.verdict,
        nowIso(),
      );
  }

  /** 最近 30 天某类别的反馈统计。 */
  stats(scope: Scope, category: string): { useful: number; useless: number; muted: boolean } {
    const since = new Date(Date.now() - 30 * 86_400_000).toISOString();
    const rows = this.db
      .prepare<
        [string, string, string, string],
        { verdict: Verdict; n: number }
      >('SELECT verdict, COUNT(*) AS n FROM feedback WHERE household_id = ? AND owner_member_id = ? AND category = ? AND created_at >= ? GROUP BY verdict')
      .all(scope.householdId, scope.memberId, category, since);
    const get = (v: Verdict) => rows.find((r) => r.verdict === v)?.n ?? 0;
    // “别再提醒”没有有效期：一旦设置就一直生效，直到用户撤销
    const muted =
      (this.db
        .prepare<
          [string, string, string],
          { n: number }
        >("SELECT COUNT(*) AS n FROM feedback WHERE household_id = ? AND owner_member_id = ? AND category = ? AND verdict = 'mute'")
        .get(scope.householdId, scope.memberId, category)?.n ?? 0) > 0;
    return { useful: get('useful'), useless: get('useless'), muted };
  }

  unmute(scope: Scope, category: string): void {
    this.db
      .prepare(
        "DELETE FROM feedback WHERE household_id = ? AND owner_member_id = ? AND category = ? AND verdict = 'mute'",
      )
      .run(scope.householdId, scope.memberId, category);
  }

  mutedCategories(scope: Scope): string[] {
    return this.db
      .prepare<[string, string], { category: string }>(
        "SELECT DISTINCT category FROM feedback WHERE household_id = ? AND owner_member_id = ? AND verdict = 'mute'",
      )
      .all(scope.householdId, scope.memberId)
      .map((r) => r.category);
  }
}

// ===========================================================================
// 情境（是否在家）
// ===========================================================================

export class PresenceRepo {
  constructor(private readonly db: Db) {}

  /** 更新是否在家。返回状态是否发生变化（离家 / 到家事件）。 */
  set(scope: Scope, atHome: boolean): { changed: boolean; previous: boolean | null } {
    const prev = this.get(scope);
    if (prev.atHome === atHome) return { changed: false, previous: prev.atHome };
    this.db
      .prepare(
        `INSERT INTO presence (household_id, owner_member_id, at_home, changed_at) VALUES (?, ?, ?, ?)
         ON CONFLICT (household_id, owner_member_id) DO UPDATE SET at_home = excluded.at_home, changed_at = excluded.changed_at`,
      )
      .run(scope.householdId, scope.memberId, atHome ? 1 : 0, nowIso());
    return { changed: true, previous: prev.atHome };
  }

  get(scope: Scope): { atHome: boolean | null; changedAt: string | null } {
    const row = this.db
      .prepare<
        [string, string],
        { at_home: number | null; changed_at: string }
      >('SELECT at_home, changed_at FROM presence WHERE household_id = ? AND owner_member_id = ?')
      .get(scope.householdId, scope.memberId);
    return { atHome: row ? row.at_home === 1 : null, changedAt: row?.changed_at ?? null };
  }
}

// ===========================================================================
// 记账
// ===========================================================================

export interface Txn {
  id: string;
  direction: 'out' | 'in';
  amount: number;
  merchant: string | null;
  category: string;
  cardTail: string | null;
  occurredAt: string;
}

export class FinanceRepo {
  constructor(private readonly db: Db) {}

  /** 由信号记账：同一信号只记一次。 */
  addFromSignal(
    scope: Scope,
    input: {
      signalId?: string;
      direction: 'out' | 'in';
      amount: number;
      merchant?: string;
      category: string;
      cardTail?: string;
      occurredAt: string;
      note?: string;
    },
  ): Txn | undefined {
    const id = newId('txn');
    const r = this.db
      .prepare(
        `INSERT OR IGNORE INTO fin_txn (id, household_id, owner_member_id, direction, amount, merchant, category, card_tail, occurred_at, signal_id, note, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        input.direction,
        input.amount,
        input.merchant ?? null,
        input.category,
        input.cardTail ?? null,
        input.occurredAt,
        input.signalId ?? null,
        input.note ?? null,
        nowIso(),
      );
    if (r.changes === 0) return undefined;
    return {
      id,
      direction: input.direction,
      amount: input.amount,
      merchant: input.merchant ?? null,
      category: input.category,
      cardTail: input.cardTail ?? null,
      occurredAt: input.occurredAt,
    };
  }

  list(scope: Scope, from: Date, to: Date, limit = 200): Txn[] {
    return this.db
      .prepare<
        [string, string, string, string, number],
        {
          id: string;
          direction: 'out' | 'in';
          amount: number;
          merchant: string | null;
          category: string;
          card_tail: string | null;
          occurred_at: string;
        }
      >(
        'SELECT id, direction, amount, merchant, category, card_tail, occurred_at FROM fin_txn WHERE household_id = ? AND owner_member_id = ? AND occurred_at >= ? AND occurred_at < ? ORDER BY occurred_at DESC LIMIT ?',
      )
      .all(scope.householdId, scope.memberId, from.toISOString(), to.toISOString(), limit)
      .map((r) => ({
        id: r.id,
        direction: r.direction,
        amount: r.amount,
        merchant: r.merchant,
        category: r.category,
        cardTail: r.card_tail,
        occurredAt: r.occurred_at,
      }));
  }

  /** 同一商户、同一金额、指定时间窗口内的支出（疑似重复扣款检测）。 */
  similar(
    scope: Scope,
    input: { merchant: string; amount: number; around: Date; windowMs: number; excludeId?: string },
  ): Txn[] {
    const from = new Date(input.around.getTime() - input.windowMs).toISOString();
    const to = new Date(input.around.getTime() + input.windowMs).toISOString();
    return this.list(scope, new Date(from), new Date(to), 20).filter(
      (t) =>
        t.direction === 'out' &&
        t.merchant === input.merchant &&
        Math.abs(t.amount - input.amount) < 0.005 &&
        t.id !== input.excludeId,
    );
  }

  /**
   * 导入一笔账（支付宝 / 微信 / 银行账单文件）：externalId 去重。
   * 与短信自动记账可能重复（同一笔消费既有短信又在账单里）：同一时间 ±10 分钟、同金额、同方向的已有记录视为同一笔，跳过。
   */
  importTxn(
    scope: Scope,
    input: {
      externalId: string;
      source: string;
      direction: 'out' | 'in';
      amount: number;
      merchant?: string;
      category: string;
      occurredAt: string;
      note?: string;
    },
  ): 'added' | 'duplicate' | 'matched' {
    const t = new Date(input.occurredAt).getTime();
    const near = this.db
      .prepare<[string, string, string, string, string, number], { n: number }>(
        `SELECT COUNT(*) AS n FROM fin_txn WHERE household_id = ? AND owner_member_id = ? AND direction = ?
         AND occurred_at >= ? AND occurred_at <= ? AND ABS(amount - ?) < 0.005`,
      )
      .get(
        scope.householdId,
        scope.memberId,
        input.direction,
        new Date(t - 10 * 60_000).toISOString(),
        new Date(t + 10 * 60_000).toISOString(),
        input.amount,
      );
    if ((near?.n ?? 0) > 0) return 'matched';
    const r = this.db
      .prepare(
        `INSERT OR IGNORE INTO fin_txn (id, household_id, owner_member_id, direction, amount, merchant, category, occurred_at, note, created_at, source, external_id)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        newId('txn'),
        scope.householdId,
        scope.memberId,
        input.direction,
        input.amount,
        input.merchant ?? null,
        input.category,
        input.occurredAt,
        input.note ?? null,
        nowIso(),
        input.source,
        input.externalId,
      );
    return r.changes > 0 ? 'added' : 'duplicate';
  }

  /** 删除一笔账（撤销自动记账）。 */
  delete(scope: Scope, id: string): boolean {
    return (
      this.db
        .prepare('DELETE FROM fin_txn WHERE id = ? AND household_id = ? AND owner_member_id = ?')
        .run(id, scope.householdId, scope.memberId).changes > 0
    );
  }

  /** 改分类（主人纠正）；返回原分类，供学习商户 → 类别的映射。 */
  recategorize(
    scope: Scope,
    id: string,
    category: string,
  ): { merchant: string | null; previous: string } | undefined {
    const row = this.db
      .prepare<
        [string, string, string],
        { merchant: string | null; category: string }
      >('SELECT merchant, category FROM fin_txn WHERE id = ? AND household_id = ? AND owner_member_id = ?')
      .get(id, scope.householdId, scope.memberId);
    if (!row) return undefined;
    this.db.prepare('UPDATE fin_txn SET category = ? WHERE id = ?').run(category, id);
    // 同一商户的其他账目一起改（主人纠正一次，历史一起修正）
    if (row.merchant) {
      this.db
        .prepare(
          'UPDATE fin_txn SET category = ? WHERE household_id = ? AND owner_member_id = ? AND merchant = ? AND category = ?',
        )
        .run(category, scope.householdId, scope.memberId, row.merchant, row.category);
    }
    return { merchant: row.merchant, previous: row.category };
  }

  /**
   * 周期性扣费（订阅）识别：同一商户、金额相近（±5%）、在最近 N 个月里每月出现。
   * 返回每个订阅的商户、平均金额、最近一次日期、出现次数。
   */
  recurring(
    scope: Scope,
    now: Date,
    months = 4,
  ): Array<{ merchant: string; amount: number; lastAt: string; count: number; category: string }> {
    const from = new Date(now.getTime() - months * 31 * 86_400_000).toISOString();
    const rows = this.db
      .prepare<
        [string, string, string],
        { merchant: string; amount: number; occurred_at: string; category: string }
      >(
        `SELECT merchant, amount, occurred_at, category FROM fin_txn WHERE household_id = ? AND owner_member_id = ?
         AND direction = 'out' AND merchant IS NOT NULL AND occurred_at >= ? ORDER BY occurred_at`,
      )
      .all(scope.householdId, scope.memberId, from);
    const byMerchant = new Map<string, typeof rows>();
    for (const r of rows) byMerchant.set(r.merchant, [...(byMerchant.get(r.merchant) ?? []), r]);
    const out: Array<{
      merchant: string;
      amount: number;
      lastAt: string;
      count: number;
      category: string;
    }> = [];
    for (const [merchant, list] of byMerchant) {
      if (list.length < 2) continue;
      // 按月份去重：每月取一笔，金额相近
      const monthly = new Map<string, number>();
      for (const r of list) monthly.set(r.occurred_at.slice(0, 7), r.amount);
      const amounts = [...monthly.values()];
      if (amounts.length < 2) continue;
      const avg = amounts.reduce((a, b) => a + b, 0) / amounts.length;
      if (!amounts.every((a) => Math.abs(a - avg) <= avg * 0.05 + 0.01)) continue;
      // 连续月份：最早与最晚之间的月份数应与出现次数一致（允许缺一个月）
      const keys = [...monthly.keys()].sort();
      const span = monthIndex(keys[keys.length - 1] ?? '') - monthIndex(keys[0] ?? '') + 1;
      if (span > amounts.length + 1) continue;
      const last = list[list.length - 1];
      if (!last) continue;
      out.push({
        merchant,
        amount: round2(avg),
        lastAt: last.occurred_at,
        count: amounts.length,
        category: last.category,
      });
    }
    return out.sort((a, b) => b.amount - a.amount);
  }

  /** 区间内按类别汇总支出。 */
  summary(
    scope: Scope,
    from: Date,
    to: Date,
  ): {
    totalOut: number;
    totalIn: number;
    byCategory: Array<{ category: string; amount: number; count: number }>;
  } {
    const rows = this.db
      .prepare<
        [string, string, string, string],
        { direction: 'out' | 'in'; category: string; amount: number; n: number }
      >(
        `SELECT direction, category, SUM(amount) AS amount, COUNT(*) AS n FROM fin_txn
         WHERE household_id = ? AND owner_member_id = ? AND occurred_at >= ? AND occurred_at < ? GROUP BY direction, category`,
      )
      .all(scope.householdId, scope.memberId, from.toISOString(), to.toISOString());
    const out = rows.filter((r) => r.direction === 'out');
    return {
      totalOut: round2(out.reduce((s, r) => s + r.amount, 0)),
      totalIn: round2(rows.filter((r) => r.direction === 'in').reduce((s, r) => s + r.amount, 0)),
      byCategory: out
        .map((r) => ({ category: r.category, amount: round2(r.amount), count: r.n }))
        .sort((a, b) => b.amount - a.amount),
    };
  }
}

const round2 = (n: number) => Math.round(n * 100) / 100;
const monthIndex = (ym: string) => Number(ym.slice(0, 4)) * 12 + Number(ym.slice(5, 7));
