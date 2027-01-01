import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/**
 * 管家任务（docs/GAP_ANALYSIS.md 3.1）：交代一件事 → 后台执行 → 推送结果。
 * 任务在自己的会话里执行，GET 返回 conversationId，客户端可以打开会话看过程、接着追问。
 */
export function registerTaskRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };
  const idParam = z.object({ id: z.string().min(1).max(64) });

  const createBody = z
    .object({
      prompt: z.string().trim().min(2).max(4000),
      title: z.string().trim().min(1).max(80).optional(),
      /** 指定引擎（默认：tasks.engine 或默认引擎） */
      engine: z.string().min(1).optional(),
    })
    .strict();

  app.post('/api/v1/tasks', { preHandler: auth }, async (req, reply) => {
    const p = principalOf(req);
    const scope = scopeOf(req);
    const body = parseBody(createBody, req.body);
    const engineId = body.engine ?? ctx.taskEngine();
    if (!ctx.engines.has(engineId))
      throw new HearthError('unknown_engine', `未配置的引擎：${engineId}`, 400);
    const title = body.title ?? body.prompt.replace(/\s+/g, ' ').slice(0, 40);
    const conversation = ctx.store.conversations.create(scope, engineId, `任务：${title}`);
    const task = ctx.store.tasks.create(scope, {
      engineId,
      conversationId: conversation.id,
      title,
      prompt: body.prompt,
    });
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'task.create',
      decision: 'ok',
      target: task.id,
      detail: { engine: engineId },
    });
    // 立即尝试启动（不等下一轮调度）
    ctx.tasks.pump();
    return reply.status(201).send(ctx.store.tasks.get(scope, task.id) ?? task);
  });

  app.get('/api/v1/tasks', { preHandler: auth }, async (req) => ({
    tasks: ctx.store.tasks.list(scopeOf(req), 50),
  }));

  app.get('/api/v1/tasks/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const t = ctx.store.tasks.get(scopeOf(req), id);
    if (!t) throw new HearthError('not_found', '任务不存在', 404);
    return t;
  });

  app.post('/api/v1/tasks/:id/cancel', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const scope = scopeOf(req);
    if (!ctx.store.tasks.get(scope, id)) throw new HearthError('not_found', '任务不存在', 404);
    if (!ctx.tasks.cancel(scope, id)) throw new HearthError('conflict', '任务已经结束', 409);
    return ctx.store.tasks.get(scope, id);
  });
}
