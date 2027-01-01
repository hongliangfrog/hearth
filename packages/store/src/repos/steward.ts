import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import { storeEvents } from '../events.js';
import type { Scope } from './memories.js';

/*
 * 自主管家的数据（docs/STEWARD.md）：观察流、授权、设备能力清单、设备指令、工作笔记、自约闹钟、工作记录。
 */

// ===========================================================================
// 观察流
// ===========================================================================

export interface Observation {
  id: string;
  source: string;
  kind: string;
  title: string | null;
  body: string;
  meta: Record<string, unknown>;
  occurredAt: string;
  createdAt: string;
}

export interface ObservationInput {
  source: string;
  kind: string;
  title?: string | null;
  body: string;
  meta?: Record<string, unknown>;
  /** 同一来源的同一条内容只收一次 */
  dedupeKey?: string;
  occurredAt?: string;
}

interface ObsRow {
  id: string;
  source: string;
  kind: string;
  title: string | null;
  body: string;
  meta_json: string;
  occurred_at: string;
  created_at: string;
}

const toObs = (r: ObsRow): Observation => ({
  id: r.id,
  source: r.source,
  kind: r.kind,
  title: r.title,
  body: r.body,
  meta: JSON.parse(r.meta_json) as Record<string, unknown>,
  occurredAt: r.occurred_at,
  createdAt: r.created_at,
});

const OBS_COLS = 'id, source, kind, title, body, meta_json, occurred_at, created_at';

export class ObservationRepo {
  constructor(private readonly db: Db) {}

  /** 写入一条观察；重复（dedupeKey 相同）时返回 undefined。 */
  add(scope: Scope, input: ObservationInput): Observation | undefined {
    const now = nowIso();
    const row: ObsRow = {
      id: newId('obs'),
      source: input.source.slice(0, 40),
      kind: input.kind.slice(0, 40),
      title: input.title?.slice(0, 300) ?? null,
      body: input.body.slice(0, 8000),
      meta_json: JSON.stringify(input.meta ?? {}),
      occurred_at: input.occurredAt ?? now,
      created_at: now,
    };
    const r = this.db
      .prepare(
        `INSERT OR IGNORE INTO observation (id, household_id, member_id, source, kind, title, body, meta_json, dedupe_key, occurred_at, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        row.id,
        scope.householdId,
        scope.memberId,
        row.source,
        row.kind,
        row.title,
        row.body,
        row.meta_json,
        input.dedupeKey ?? null,
        row.occurred_at,
        row.created_at,
      );
    return r.changes > 0 ? toObs(row) : undefined;
  }

  unseenCount(scope: Scope): number {
    return (
      this.db
        .prepare<
          [string, string],
          { n: number }
        >('SELECT COUNT(*) AS n FROM observation WHERE household_id = ? AND member_id = ? AND seen_at IS NULL')
        .get(scope.householdId, scope.memberId)?.n ?? 0
    );
  }

  /** 最早一条未看的观察的时间（判断是否该醒了）。 */
  oldestUnseen(scope: Scope): string | undefined {
    return this.db
      .prepare<
        [string, string],
        { created_at: string }
      >('SELECT created_at FROM observation WHERE household_id = ? AND member_id = ? AND seen_at IS NULL ORDER BY created_at LIMIT 1')
      .get(scope.householdId, scope.memberId)?.created_at;
  }

  unseen(scope: Scope, limit = 40): Observation[] {
    return this.db
      .prepare<
        [string, string, number],
        ObsRow
      >(`SELECT ${OBS_COLS} FROM observation WHERE household_id = ? AND member_id = ? AND seen_at IS NULL ORDER BY created_at LIMIT ?`)
      .all(scope.householdId, scope.memberId, limit)
      .map(toObs);
  }

  markSeen(ids: string[]): void {
    if (ids.length === 0) return;
    const stmt = this.db.prepare('UPDATE observation SET seen_at = ? WHERE id = ?');
    const now = nowIso();
    this.db.transaction(() => {
      for (const id of ids) stmt.run(now, id);
    })();
  }

  /** 按来源 / 关键词回看（observations_read 工具）。 */
  search(
    scope: Scope,
    opts: { source?: string; query?: string; days?: number; limit?: number },
  ): Observation[] {
    const where = ['household_id = @h', 'member_id = @m', 'created_at >= @since'];
    const params: Record<string, unknown> = {
      h: scope.householdId,
      m: scope.memberId,
      since: new Date(Date.now() - (opts.days ?? 7) * 86_400_000).toISOString(),
      limit: opts.limit ?? 20,
    };
    if (opts.source) {
      where.push('source = @source');
      params['source'] = opts.source;
    }
    if (opts.query) {
      where.push("(body LIKE @q ESCAPE '\\' OR title LIKE @q ESCAPE '\\')");
      params['q'] = `%${opts.query.replace(/[\\%_]/g, (c) => `\\${c}`)}%`;
    }
    return this.db
      .prepare<Record<string, unknown>, ObsRow>(
        `SELECT ${OBS_COLS} FROM observation WHERE ${where.join(' AND ')} ORDER BY created_at DESC LIMIT @limit`,
      )
      .all(params)
      .map(toObs);
  }

  /** 删除超过 days 天的观察（原始信息不长期保留）。 */
  purgeOlderThan(days: number): number {
    return this.db
      .prepare('DELETE FROM observation WHERE created_at < ?')
      .run(new Date(Date.now() - days * 86_400_000).toISOString()).changes;
  }
}

// ===========================================================================
// 授权
// ===========================================================================

export class GrantRepo {
  constructor(private readonly db: Db) {}

  /** 该成员已开启的能力 ID。 */
  enabled(scope: Scope): Set<string> {
    return new Set(
      this.db
        .prepare<[string, string], { capability: string }>(
          'SELECT capability FROM capability_grant WHERE household_id = ? AND member_id = ? AND enabled = 1',
        )
        .all(scope.householdId, scope.memberId)
        .map((r) => r.capability),
    );
  }

  set(scope: Scope, capability: string, enabled: boolean): void {
    this.db
      .prepare(
        `INSERT INTO capability_grant (household_id, member_id, capability, enabled, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(household_id, member_id, capability) DO UPDATE SET enabled = excluded.enabled, updated_at = excluded.updated_at`,
      )
      .run(scope.householdId, scope.memberId, capability, enabled ? 1 : 0, nowIso());
  }
}

// ===========================================================================
// 设备能力清单
// ===========================================================================

/** 手机上报的一项能力（docs/STEWARD.md 第 4 节）。 */
export interface DeviceCapability {
  id: string;
  /** sense：只提供观察；tool：提供动作；both：两者都有 */
  kind: 'sense' | 'tool' | 'both';
  title: string;
  description: string;
  /** 系统权限是否已授予（手机侧） */
  permitted: boolean;
  actions: DeviceAction[];
}

export interface DeviceAction {
  name: string;
  description: string;
  risk: 'read' | 'write' | 'external';
  /** JSON Schema（object） */
  params: Record<string, unknown>;
}

export class DeviceManifestRepo {
  constructor(private readonly db: Db) {}

  put(scope: Scope, tokenId: string, capabilities: DeviceCapability[]): void {
    this.db
      .prepare(
        `INSERT INTO device_manifest (token_id, household_id, member_id, manifest_json, updated_at) VALUES (?, ?, ?, ?, ?)
         ON CONFLICT(token_id) DO UPDATE SET manifest_json = excluded.manifest_json, updated_at = excluded.updated_at`,
      )
      .run(tokenId, scope.householdId, scope.memberId, JSON.stringify(capabilities), nowIso());
  }

  /** 该成员所有设备上报的能力（同一能力多台设备时取最近上报的那台）。 */
  forMember(scope: Scope): DeviceCapability[] {
    const rows = this.db
      .prepare<
        [string, string],
        { manifest_json: string }
      >('SELECT manifest_json FROM device_manifest WHERE household_id = ? AND member_id = ? ORDER BY updated_at DESC')
      .all(scope.householdId, scope.memberId);
    const seen = new Map<string, DeviceCapability>();
    for (const r of rows) {
      for (const c of JSON.parse(r.manifest_json) as DeviceCapability[]) {
        if (!seen.has(c.id)) seen.set(c.id, c);
      }
    }
    return [...seen.values()];
  }
}

// ===========================================================================
// 设备指令
// ===========================================================================

export type DeviceCommandStatus = 'queued' | 'claimed' | 'done' | 'failed' | 'expired';

export interface DeviceCommand {
  id: string;
  capability: string;
  action: string;
  args: Record<string, unknown>;
  status: DeviceCommandStatus;
  result: { ok: boolean; text: string } | null;
  createdAt: string;
}

interface CmdRow {
  id: string;
  capability: string;
  action: string;
  args_json: string;
  status: DeviceCommandStatus;
  result_json: string | null;
  created_at: string;
}

const toCmd = (r: CmdRow): DeviceCommand => ({
  id: r.id,
  capability: r.capability,
  action: r.action,
  args: JSON.parse(r.args_json) as Record<string, unknown>,
  status: r.status,
  result: r.result_json ? (JSON.parse(r.result_json) as { ok: boolean; text: string }) : null,
  createdAt: r.created_at,
});

export class DeviceCommandRepo {
  constructor(private readonly db: Db) {}

  enqueue(
    scope: Scope,
    input: { capability: string; action: string; args: Record<string, unknown> },
    ttlMs = 30 * 60_000,
  ): DeviceCommand {
    const now = new Date();
    const row: CmdRow = {
      id: newId('cmd'),
      capability: input.capability,
      action: input.action,
      args_json: JSON.stringify(input.args),
      status: 'queued',
      result_json: null,
      created_at: now.toISOString(),
    };
    this.db
      .prepare(
        `INSERT INTO device_command (id, household_id, member_id, capability, action, args_json, status, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, 'queued', ?, ?)`,
      )
      .run(
        row.id,
        scope.householdId,
        scope.memberId,
        row.capability,
        row.action,
        row.args_json,
        row.created_at,
        new Date(now.getTime() + ttlMs).toISOString(),
      );
    storeEvents.publish({
      type: 'command',
      householdId: scope.householdId,
      memberId: scope.memberId,
    });
    return toCmd(row);
  }

  get(id: string): DeviceCommand | undefined {
    const r = this.db
      .prepare<
        [string],
        CmdRow
      >('SELECT id, capability, action, args_json, status, result_json, created_at FROM device_command WHERE id = ?')
      .get(id);
    return r ? toCmd(r) : undefined;
  }

  /** 手机领取待执行的指令（原子地标记为 claimed）。 */
  claim(scope: Scope, limit = 10): DeviceCommand[] {
    return this.db.transaction(() => {
      const now = nowIso();
      this.db
        .prepare(
          "UPDATE device_command SET status = 'expired' WHERE status IN ('queued','claimed') AND expires_at <= ?",
        )
        .run(now);
      const rows = this.db
        .prepare<[string, string, number], CmdRow>(
          `SELECT id, capability, action, args_json, status, result_json, created_at FROM device_command
           WHERE household_id = ? AND member_id = ? AND status = 'queued' ORDER BY created_at LIMIT ?`,
        )
        .all(scope.householdId, scope.memberId, limit);
      const stmt = this.db.prepare(
        "UPDATE device_command SET status = 'claimed', claimed_at = ? WHERE id = ?",
      );
      for (const r of rows) stmt.run(now, r.id);
      return rows.map((r) => ({ ...toCmd(r), status: 'claimed' as const }));
    })();
  }

  /** 回传结果：只有本人设备、且指令还没结束时才生效。 */
  complete(scope: Scope, id: string, result: { ok: boolean; text: string }): boolean {
    return (
      this.db
        .prepare(
          `UPDATE device_command SET status = ?, result_json = ?, finished_at = ?
           WHERE id = ? AND household_id = ? AND member_id = ? AND status IN ('queued','claimed')`,
        )
        .run(
          result.ok ? 'done' : 'failed',
          JSON.stringify({ ok: result.ok, text: result.text.slice(0, 8000) }),
          nowIso(),
          id,
          scope.householdId,
          scope.memberId,
        ).changes > 0
    );
  }
}

// ===========================================================================
// 工作笔记、自约闹钟、工作记录
// ===========================================================================

export interface StewardNote {
  id: string;
  content: string;
  /** steward：管家自己总结；owner：主人要求的 */
  origin: 'steward' | 'owner';
  createdAt: string;
}

export interface StewardRun {
  id: string;
  trigger: string;
  observations: number;
  toolCalls: number;
  summary: string | null;
  status: 'running' | 'done' | 'failed' | 'idle';
  startedAt: string;
  finishedAt: string | null;
}

export class StewardRepo {
  constructor(private readonly db: Db) {}

  // ---- 工作笔记 ----

  notes(scope: Scope, limit = 50): StewardNote[] {
    return this.db
      .prepare<
        [string, string, number],
        { id: string; content: string; origin: 'steward' | 'owner'; created_at: string }
      >(
        'SELECT id, content, origin, created_at FROM steward_note WHERE household_id = ? AND member_id = ? ORDER BY created_at DESC LIMIT ?',
      )
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => ({ id: r.id, content: r.content, origin: r.origin, createdAt: r.created_at }));
  }

  addNote(scope: Scope, content: string, origin: StewardNote['origin']): StewardNote {
    const note: StewardNote = {
      id: newId('snt'),
      content: content.trim().slice(0, 500),
      origin,
      createdAt: nowIso(),
    };
    this.db
      .prepare(
        'INSERT INTO steward_note (id, household_id, member_id, content, origin, created_at) VALUES (?, ?, ?, ?, ?, ?)',
      )
      .run(note.id, scope.householdId, scope.memberId, note.content, note.origin, note.createdAt);
    return note;
  }

  removeNote(scope: Scope, id: string): boolean {
    return (
      this.db
        .prepare('DELETE FROM steward_note WHERE id = ? AND household_id = ? AND member_id = ?')
        .run(id, scope.householdId, scope.memberId).changes > 0
    );
  }

  // ---- 自约闹钟 ----

  schedule(scope: Scope, at: Date, reason: string): string {
    const id = newId('swk');
    this.db
      .prepare(
        'INSERT INTO steward_wake (id, household_id, member_id, at, reason) VALUES (?, ?, ?, ?, ?)',
      )
      .run(id, scope.householdId, scope.memberId, at.toISOString(), reason.slice(0, 300));
    return id;
  }

  /** 到点的闹钟（跨成员），领取后标记完成。 */
  takeDueWakes(now: Date): Array<{ householdId: string; memberId: string; reason: string }> {
    return this.db.transaction(() => {
      const rows = this.db
        .prepare<
          [string],
          { id: string; household_id: string; member_id: string; reason: string }
        >('SELECT id, household_id, member_id, reason FROM steward_wake WHERE done_at IS NULL AND at <= ? ORDER BY at LIMIT 50')
        .all(now.toISOString());
      const stmt = this.db.prepare('UPDATE steward_wake SET done_at = ? WHERE id = ?');
      for (const r of rows) stmt.run(now.toISOString(), r.id);
      return rows.map((r) => ({
        householdId: r.household_id,
        memberId: r.member_id,
        reason: r.reason,
      }));
    })();
  }

  upcomingWakes(scope: Scope, limit = 10): Array<{ at: string; reason: string }> {
    return this.db
      .prepare<
        [string, string, number],
        { at: string; reason: string }
      >('SELECT at, reason FROM steward_wake WHERE household_id = ? AND member_id = ? AND done_at IS NULL ORDER BY at LIMIT ?')
      .all(scope.householdId, scope.memberId, limit);
  }

  // ---- 工作记录 ----

  startRun(scope: Scope, trigger: string, observations: number): string {
    const id = newId('srn');
    this.db
      .prepare(
        "INSERT INTO steward_run (id, household_id, member_id, trigger, observations, status, started_at) VALUES (?, ?, ?, ?, ?, 'running', ?)",
      )
      .run(id, scope.householdId, scope.memberId, trigger.slice(0, 200), observations, nowIso());
    return id;
  }

  finishRun(
    id: string,
    r: { status: StewardRun['status']; toolCalls: number; summary?: string },
  ): void {
    this.db
      .prepare(
        'UPDATE steward_run SET status = ?, tool_calls = ?, summary = ?, finished_at = ? WHERE id = ?',
      )
      .run(r.status, r.toolCalls, r.summary?.slice(0, 4000) ?? null, nowIso(), id);
  }

  runs(scope: Scope, limit = 30): StewardRun[] {
    return this.db
      .prepare<
        [string, string, number],
        {
          id: string;
          trigger: string;
          observations: number;
          tool_calls: number;
          summary: string | null;
          status: StewardRun['status'];
          started_at: string;
          finished_at: string | null;
        }
      >(
        'SELECT id, trigger, observations, tool_calls, summary, status, started_at, finished_at FROM steward_run WHERE household_id = ? AND member_id = ? ORDER BY started_at DESC LIMIT ?',
      )
      .all(scope.householdId, scope.memberId, limit)
      .map((r) => ({
        id: r.id,
        trigger: r.trigger,
        observations: r.observations,
        toolCalls: r.tool_calls,
        summary: r.summary,
        status: r.status,
        startedAt: r.started_at,
        finishedAt: r.finished_at,
      }));
  }

  /** since 之后的工作循环次数（每日上限）。 */
  runsSince(scope: Scope, since: Date): number {
    return (
      this.db
        .prepare<
          [string, string, string],
          { n: number }
        >('SELECT COUNT(*) AS n FROM steward_run WHERE household_id = ? AND member_id = ? AND started_at >= ?')
        .get(scope.householdId, scope.memberId, since.toISOString())?.n ?? 0
    );
  }

  lastRunAt(scope: Scope): string | undefined {
    return this.db
      .prepare<
        [string, string],
        { started_at: string }
      >('SELECT started_at FROM steward_run WHERE household_id = ? AND member_id = ? ORDER BY started_at DESC LIMIT 1')
      .get(scope.householdId, scope.memberId)?.started_at;
  }

  /** 进程重启时把“运行中”的记录标记为失败。 */
  failInterrupted(): number {
    return this.db
      .prepare(
        "UPDATE steward_run SET status = 'failed', summary = COALESCE(summary, '服务重启，本次中断'), finished_at = ? WHERE status = 'running'",
      )
      .run(nowIso()).changes;
  }
}
