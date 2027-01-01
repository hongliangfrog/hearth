import { newId } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

export type TaskStatus = 'queued' | 'running' | 'done' | 'failed' | 'cancelled';

/** 任务类型：ask 主人交代的事；review 管家的每日复盘；brief 每日简报（均系统发起）。 */
export type TaskKind = 'ask' | 'review' | 'brief' | 'advice';

export interface ButlerTask {
  id: string;
  ownerMemberId: string;
  engineId: string;
  conversationId: string;
  kind: TaskKind;
  title: string;
  prompt: string;
  status: TaskStatus;
  result: string | null;
  error: string | null;
  toolCalls: number;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
}

interface Row {
  id: string;
  household_id: string;
  owner_member_id: string;
  engine_id: string;
  conversation_id: string;
  kind: TaskKind;
  title: string;
  prompt: string;
  status: TaskStatus;
  result: string | null;
  error: string | null;
  tool_calls: number;
  created_at: string;
  started_at: string | null;
  finished_at: string | null;
}

const toTask = (r: Row): ButlerTask => ({
  id: r.id,
  ownerMemberId: r.owner_member_id,
  engineId: r.engine_id,
  conversationId: r.conversation_id,
  kind: r.kind,
  title: r.title,
  prompt: r.prompt,
  status: r.status,
  result: r.result,
  error: r.error,
  toolCalls: r.tool_calls,
  createdAt: r.created_at,
  startedAt: r.started_at,
  finishedAt: r.finished_at,
});

export class TaskRepo {
  constructor(private readonly db: Db) {}

  create(
    scope: Scope,
    input: {
      engineId: string;
      conversationId: string;
      kind?: TaskKind;
      title: string;
      prompt: string;
      at?: Date;
    },
  ): ButlerTask {
    const id = newId('tsk');
    this.db
      .prepare(
        `INSERT INTO butler_task (id, household_id, owner_member_id, engine_id, conversation_id, kind, title, prompt, status, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'queued', ?)`,
      )
      .run(
        id,
        scope.householdId,
        scope.memberId,
        input.engineId,
        input.conversationId,
        input.kind ?? 'ask',
        input.title.slice(0, 80),
        input.prompt,
        (input.at ?? new Date()).toISOString(),
      );
    const t = this.get(scope, id);
    if (!t) throw new Error('task insert failed');
    return t;
  }

  get(scope: Scope, id: string): ButlerTask | undefined {
    const r = this.db
      .prepare<
        [string, string, string],
        Row
      >('SELECT * FROM butler_task WHERE id = ? AND household_id = ? AND owner_member_id = ?')
      .get(id, scope.householdId, scope.memberId);
    return r ? toTask(r) : undefined;
  }

  list(scope: Scope, limit = 30): ButlerTask[] {
    return this.db
      .prepare<
        [string, string, number],
        Row
      >('SELECT * FROM butler_task WHERE household_id = ? AND owner_member_id = ? ORDER BY created_at DESC LIMIT ?')
      .all(scope.householdId, scope.memberId, limit)
      .map(toTask);
  }

  /** 该会话是否有排队 / 进行中的后台任务（删除会话前挡并发，D4）。 */
  hasActiveForConversation(conversationId: string): boolean {
    return (
      (this.db
        .prepare<
          [string],
          { n: number }
        >("SELECT COUNT(*) AS n FROM butler_task WHERE conversation_id = ? AND status IN ('queued','running')")
        .get(conversationId)?.n ?? 0) > 0
    );
  }

  /** 待执行的任务（跨成员，按创建时间）。created_at 在将来的是等待重试的，到点才领取。 */
  queued(limit = 5, now = new Date()): Array<ButlerTask & { householdId: string }> {
    return this.db
      .prepare<[string, number], Row>(
        "SELECT * FROM butler_task WHERE status = 'queued' AND created_at <= ? ORDER BY created_at LIMIT ?",
      )
      .all(now.toISOString(), limit)
      .map((r) => ({ ...toTask(r), householdId: r.household_id }));
  }

  /**
   * 失败后重试一次（docs/ENTERPRISE_ROUNDS.md R3.4）：重新排队，delayMs 后才会被领取。
   * 用 error 字段标记“已重试”，同一任务只重试一次。返回是否安排了重试。
   */
  retryLater(id: string, delayMs: number, now = new Date()): boolean {
    return (
      this.db
        .prepare(
          "UPDATE butler_task SET status = 'queued', created_at = ?, started_at = NULL, error = 'retry' WHERE id = ? AND status = 'running' AND (error IS NULL OR error != 'retry')",
        )
        .run(new Date(now.getTime() + delayMs).toISOString(), id).changes > 0
    );
  }

  /** 原子地领取一个排队中的任务；已被领取时返回 false。 */
  claim(id: string, at = new Date()): boolean {
    return (
      this.db
        .prepare(
          "UPDATE butler_task SET status = 'running', started_at = ? WHERE id = ? AND status = 'queued'",
        )
        .run(at.toISOString(), id).changes > 0
    );
  }

  finish(
    id: string,
    outcome: {
      status: 'done' | 'failed' | 'cancelled';
      result?: string;
      error?: string;
      toolCalls: number;
    },
    at = new Date(),
  ): void {
    this.db
      .prepare(
        "UPDATE butler_task SET status = ?, result = ?, error = ?, tool_calls = ?, finished_at = ? WHERE id = ? AND status IN ('queued', 'running')",
      )
      .run(
        outcome.status,
        outcome.result ?? null,
        outcome.error ?? null,
        outcome.toolCalls,
        at.toISOString(),
        id,
      );
  }

  /**
   * 服务重启：把上次运行中断的任务自动重排一次（R06 M0 / A-P0-4）。
   * 只重排 interrupted_count 还是 0 的，并且最多一次——第二次中断就交给 failInterrupted。
   * 重排后 started_at / finished_at 清空，created_at 不变，下一轮调度立刻能领取。
   */
  requeueInterrupted(): number {
    return this.db
      .prepare(
        "UPDATE butler_task SET status = 'queued', error = 'Hearth 重启，已自动重排一次', started_at = NULL, finished_at = NULL, interrupted_count = interrupted_count + 1 WHERE status = 'running' AND interrupted_count < 1",
      )
      .run().changes;
  }

  /** 服务重启时，把仍为 running 的中断任务标记为失败（已经重排过一次，或重排次数用尽）。 */
  failInterrupted(at = new Date()): number {
    return this.db
      .prepare(
        "UPDATE butler_task SET status = 'failed', error = 'Hearth 重启，任务中断', finished_at = ? WHERE status = 'running'",
      )
      .run(at.toISOString()).changes;
  }

  /** 某成员今天是否已经有某类任务（复盘每天一次）。 */
  existsSince(scope: Scope, kind: TaskKind, since: Date): boolean {
    return (
      (this.db
        .prepare<
          [string, string, string, string],
          { n: number }
        >('SELECT COUNT(*) AS n FROM butler_task WHERE household_id = ? AND owner_member_id = ? AND kind = ? AND created_at >= ?')
        .get(scope.householdId, scope.memberId, kind, since.toISOString())?.n ?? 0) > 0
    );
  }
}
