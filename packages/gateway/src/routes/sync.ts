import type { FastifyInstance } from 'fastify';
import { HearthError, REPEATS, localDayRange, parseUserTime } from '@hearth/core';
import type { Repeat } from '@hearth/core';
import type { SyncOpKind } from '@hearth/store';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/** 离线排队的信号（与 POST /api/v1/signals 的条目一致，提交给 @hearth/butler 的接入器）。 */
interface QueuedSignal {
  sourceId: string;
  source: 'sms' | 'notification' | 'share' | 'manual';
  sender?: string;
  title?: string;
  text: string;
  receivedAt: string;
}

/**
 * 手机离线缓存与待同步队列（docs/shengji/UPGRADE_REQUIREMENTS.md D-6、T-2a）：
 *
 * - GET  /api/v1/sync        离线缓存增量：提醒、事务、日历、本月账目摘要。主机不可达时
 *                            手机用它 + 本地加密缓存支撑「今天页」与离线兜底问答。
 * - POST /api/v1/sync/queue  回放离线期间的待同步操作（端侧只解析不执行，写操作在这里
 *                            照常经过授权与审计）。按 client_op_id 幂等，重放不重复执行。
 */

const FULL_WINDOW_MS = 30 * 86_400_000;

/** 本月账目摘要（离线时也能看这个月花了多少）。 */
function financeSnapshot(
  ctx: AppContext,
  scope: { householdId: string; memberId: string },
  now: Date,
) {
  const tz = ctx.household.timezone;
  const monthStart = localDayRange(now, tz).start;
  monthStart.setDate(1);
  monthStart.setHours(0, 0, 0, 0);
  return {
    month: ctx.store.finance.summary(scope, monthStart, localDayRange(now, tz).end),
    budgets: ctx.store.budgets.list(scope),
  };
}

export function registerSyncRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  // ---------------- 离线缓存增量 ----------------

  const syncQuery = z.object({
    since: z.string().datetime().optional(),
    days: z.coerce.number().int().min(1).max(60).default(14),
  });
  app.get('/api/v1/sync', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { since, days } = syncQuery.parse(req.query);
    const now = new Date();
    const to = new Date(now.getTime() + days * 86_400_000);

    // 上次同步太久远或没带游标时全量；增量只回变化过的行
    const full =
      !since ||
      Number.isNaN(Date.parse(since)) ||
      now.getTime() - Date.parse(since) > FULL_WINDOW_MS;

    if (full) {
      return {
        serverTime: now.toISOString(),
        mode: 'full' as const,
        reminders: ctx.store.reminders.list(scope, { status: 'active', limit: 500 }),
        matters: ctx.store.matters.list(scope, { status: 'open', limit: 500 }),
        calendar: ctx.store.calendar.list(
          scope,
          localDayRange(now, ctx.household.timezone).start,
          to,
        ),
        finance: financeSnapshot(ctx, scope, now),
      };
    }
    const changed = ctx.store.matters.updatedSince(scope, since, 500);
    return {
      serverTime: now.toISOString(),
      mode: 'incremental' as const,
      reminders: ctx.store.reminders.updatedSince(scope, since, 500),
      matters: changed.filter((m) => m.status === 'open'),
      /** 已结案/忽略的事务：手机从缓存里剔除 */
      mattersRemoved: changed.filter((m) => m.status !== 'open').map((m) => m.id),
      calendar: ctx.store.calendar.list(
        scope,
        localDayRange(now, ctx.household.timezone).start,
        to,
      ),
    };
  });

  // ---------------- 待同步队列回放 ----------------

  const queuedOp = z
    .object({
      clientOpId: z.string().min(8).max(64),
      kind: z.enum(['reminder', 'capture', 'signals']),
      payload: z.record(z.string(), z.unknown()).default({}),
    })
    .strict();
  const queueBody = z.object({ ops: z.array(queuedOp).min(1).max(100) }).strict();

  app.post('/api/v1/sync/queue', { preHandler: auth, bodyLimit: 2 * 1024 * 1024 }, async (req) => {
    const p = principalOf(req);
    const { ops } = parseBody(queueBody, req.body);
    const scope = scopeOf(req);

    let replayed = 0;
    let failed = 0;
    const results = ops.map((op) => {
      try {
        const r = ctx.store.syncOps.replay(scope, op, () =>
          applyQueuedOp(ctx, scope, p.tokenId, op.kind, op.payload),
        );
        if (r.replayed) replayed++;
        return {
          clientOpId: op.clientOpId,
          status: 'ok' as const,
          replayed: r.replayed,
          result: r.result,
        };
      } catch (err) {
        // 回放失败不登记（事务已回滚）：手机可以修正后重试，不会因此丢操作
        failed++;
        return {
          clientOpId: op.clientOpId,
          status: 'error' as const,
          error: err instanceof HearthError ? err.message : '操作无法执行',
        };
      }
    });

    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `device:${p.tokenId}`,
      action: 'sync.replay',
      decision: 'ok',
      detail: { ops: ops.length, ok: ops.length - failed, replayed },
    });
    return { serverTime: new Date().toISOString(), results };
  });
}

/** 一条离线操作的实际执行。与在线入口共用同一套存储、授权与审计数据。 */
function applyQueuedOp(
  ctx: AppContext,
  scope: { householdId: string; memberId: string },
  tokenId: string,
  kind: SyncOpKind,
  payload: Record<string, unknown>,
): unknown {
  switch (kind) {
    case 'reminder': {
      const parsed = z
        .object({
          title: z.string().trim().min(1).max(100),
          due: z.string().min(8).max(40),
          repeat: z.enum(REPEATS as unknown as [Repeat, ...Repeat[]]).default('none'),
          note: z.string().max(500).optional(),
        })
        .parse(payload);
      let due: Date;
      try {
        due = parseUserTime(parsed.due, ctx.household.timezone);
      } catch {
        throw new HearthError('invalid_time', `无法解析时间：${parsed.due}`, 422);
      }
      const reminder = ctx.store.reminders.create(scope, {
        title: parsed.title,
        dueAt: due,
        repeat: parsed.repeat,
        note: [parsed.note, '离线时记下'].filter(Boolean).join(' · '),
      });
      ctx.store.journal.add(scope, {
        actor: `member:${scope.memberId}`,
        kind: 'reminder.created',
        summary: `建了提醒：${reminder.title}（离线期间记下，联网后补记）`,
        undo: { type: 'reminder', reminderId: reminder.id },
      });
      return { reminderId: reminder.id, title: reminder.title, dueAt: reminder.dueAt };
    }
    case 'capture': {
      const parsed = z
        .object({
          text: z.string().trim().min(1).max(5000),
          source: z.enum(['share', 'manual']).default('share'),
          at: z.string().datetime().optional(),
        })
        .parse(payload);
      return ctx.butler.ingestor.capture(scope, tokenId, {
        text: parsed.text,
        source: parsed.source,
        at: parsed.at ? new Date(parsed.at) : undefined,
      });
    }
    case 'signals': {
      const parsed = z.object({ signals: z.array(queuedSignal).min(1).max(200) }).parse(payload);
      const r = ctx.butler.ingestor.ingest(scope, tokenId, parsed.signals as QueuedSignal[]);
      return { accepted: r.accepted, duplicates: r.duplicates, dropped: r.dropped };
    }
  }
}

const queuedSignal = z
  .object({
    sourceId: z.string().min(1).max(200),
    source: z.enum(['sms', 'notification', 'share', 'manual']),
    sender: z.string().max(200).optional(),
    title: z.string().max(500).optional(),
    text: z.string().min(1).max(5000),
    receivedAt: z.string().datetime(),
  })
  .strict();
