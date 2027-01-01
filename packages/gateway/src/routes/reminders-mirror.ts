import type { FastifyInstance } from 'fastify';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';
import { buildMirror, detectMisses, deadlineItems, reminderItem } from '../mirror-logic.js';

/**
 * 提醒镜像接口（需求 15）：
 *   GET  /api/v1/reminders/upcoming   未来要响的提醒（手机据此对齐本机闹钟）
 *   GET  /api/v1/matters/deadlines    有硬截止的事务，含 7d/3d/1d/due 四个节点的触发时刻
 *   GET  /api/v1/mirror               上面两个合并好的镜像清单（手机只需要调这一个）
 *   POST /api/v1/mirror/fired         手机回报：这些键在本机已经响过（去重、补发检测）
 *   GET  /api/v1/mirror/misses        漏发记录（诊断页）
 */
export function registerReminderMirrorRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  app.get('/api/v1/reminders/upcoming', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const now = new Date();
    const to = new Date(now.getTime() + 60 * 86_400_000);
    const reminders = ctx.store.reminders
      .list(scope, { status: 'active', from: new Date(now.getTime() - 10 * 60_000), to, limit: 200 })
      .map(reminderItem);
    return { serverTime: now.toISOString(), items: reminders };
  });

  app.get('/api/v1/matters/deadlines', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const now = new Date();
    const horizon = new Date(now.getTime() + 60 * 86_400_000).toISOString();
    const items = ctx.store.matters
      .withDeadlineBefore(horizon)
      .filter((m) => m.householdId === scope.householdId && m.ownerMemberId === scope.memberId)
      .flatMap((m) => deadlineItems(m, now));
    return { serverTime: now.toISOString(), items };
  });

  app.get('/api/v1/mirror', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const now = new Date();
    const horizon = new Date(now.getTime() + 60 * 86_400_000);
    const reminders = ctx.store.reminders.list(scope, {
      status: 'active',
      from: new Date(now.getTime() - 10 * 60_000),
      to: horizon,
      limit: 200,
    });
    const matters = ctx.store.matters
      .withDeadlineBefore(horizon.toISOString())
      .filter((m) => m.householdId === scope.householdId && m.ownerMemberId === scope.memberId);
    return { serverTime: now.toISOString(), items: buildMirror(reminders, matters, now) };
  });

  const firedBody = z
    .object({
      fires: z
        .array(
          z
            .object({
              key: z.string().min(3).max(120),
              dueAt: z.string().datetime(),
              firedAt: z.string().datetime(),
              source: z.enum(['mirror', 'backfill']),
            })
            .strict(),
        )
        .min(1)
        .max(200),
    })
    .strict();
  app.post('/api/v1/mirror/fired', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { fires } = parseBody(firedBody, req.body);
    let fresh = 0;
    for (const f of fires) {
      if (ctx.store.reminderFires.record(scope, f.key, f.dueAt, f.source, f.firedAt)) fresh++;
    }
    return { recorded: fresh, duplicates: fires.length - fresh };
  });

  /**
   * 服务端自查漏发：已到期（超过宽限）的提醒 / 截止节点，既没有镜像回报、也没有服务端推送记录。
   * 服务端自己的推送（scheduler / deadline-guard）在成功后调用 recordServerFire 写入同一张表。
   */
  app.get('/api/v1/mirror/misses', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    return {
      misses: ctx.store.reminderFires.misses(scope, 50),
      recentFires: ctx.store.reminderFires.recentFires(scope, 30),
    };
  });

  app.post('/api/v1/mirror/scan', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const now = new Date();
    const due = ctx.store.reminders
      .list(scope, { status: 'all', from: new Date(now.getTime() - 24 * 3_600_000), to: now, limit: 200 })
      .filter((r) => r.status !== 'cancelled')
      .map(reminderItem);
    const fired = new Set(ctx.store.reminderFires.recentFires(scope, 500).map((f) => f.key));
    const misses = detectMisses(due, fired, now);
    for (const m of misses) ctx.store.reminderFires.recordMiss(scope, m.key, m.at);
    return { found: misses.length };
  });
}
