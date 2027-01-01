import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/**
 * 懂我的管家接口（需求 23、24、26–29）：
 *   多图：POST /api/v1/media/batch，GET /api/v1/media/batch/:id，GET /api/v1/media/search
 *   用户模型：GET /api/v1/traits，PATCH /api/v1/traits/:id
 *   决策：GET /api/v1/decisions，POST /api/v1/decisions/:id/choose
 *   发现：GET /api/v1/insights，POST /api/v1/insights/:id/feedback，POST /api/v1/insights/scan
 *   复盘：GET /api/v1/reviews，POST /api/v1/reviews/run
 *   手机敏感能力使用审计：POST /api/v1/device/usage，GET /api/v1/device/usage
 *   诊断：GET /api/v1/traces
 */
export function mindRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };
  const mind = () => {
    if (!ctx.mind) throw new HearthError('mind_disabled', '管家的思考能力没有启用', 503);
    return ctx.mind;
  };
  const idParam = z.object({ id: z.string().min(1).max(80) });

  /** 交给管家后台办（与 POST /api/v1/tasks 相同的流程）。 */
  const delegate = (scope: { householdId: string; memberId: string }, prompt: string, title: string): string => {
    const engineId = ctx.taskEngine();
    const conversation = ctx.store.conversations.create(scope, engineId, `任务：${title.slice(0, 40)}`);
    const task = ctx.store.tasks.create(scope, { engineId, conversationId: conversation.id, title: title.slice(0, 40), prompt });
    ctx.store.audit.write({
      ...scope,
      actor: `member:${scope.memberId}`,
      action: 'task.create',
      decision: 'ok',
      target: task.id,
      detail: { engine: engineId, via: 'mind' },
    });
    ctx.tasks.pump();
    return task.id;
  };

  // ---------------- 多图 ----------------

  const batchBody = z
    .object({
      source: z.enum(['share', 'gallery', 'screenshot', 'capture', 'chat']),
      note: z.string().max(500).optional(),
      images: z
        .array(
          z
            .object({
              data: z.string().min(100).max(6 * 1024 * 1024),
              mimeType: z.enum(['image/jpeg', 'image/png', 'image/webp']),
              ocrText: z.string().max(20_000).optional(),
            })
            .strict(),
        )
        .min(1)
        .max(20),
    })
    .strict();

  app.post('/api/v1/media/batch', { preHandler: auth, bodyLimit: 60 * 1024 * 1024 }, async (req, reply) => {
    const scope = scopeOf(req);
    const body = parseBody(batchBody, req.body);
    const batch = mind().media.submit(scope, body);
    ctx.mind?.service.touch(scope);
    ctx.store.audit.write({
      ...scope,
      actor: `member:${scope.memberId}`,
      action: 'media.batch',
      decision: 'ok',
      target: batch.id,
      detail: { count: batch.count, source: body.source },
    });
    reply.code(202);
    return batch;
  });

  app.get('/api/v1/media/batch/:id', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    const batch = ctx.store.media.getBatch(scopeOf(req), id);
    if (!batch) throw new HearthError('not_found', '没有这批图片', 404);
    return batch;
  });

  app.get('/api/v1/media/search', { preHandler: auth }, async (req) => {
    const { q } = parseBody(z.object({ q: z.string().min(1).max(40) }), req.query);
    return { items: ctx.store.media.search(scopeOf(req), q, 30) };
  });

  // ---------------- 用户模型 ----------------

  app.get('/api/v1/traits', { preHandler: auth }, async (req) => {
    return { items: ctx.store.traits.list(scopeOf(req), { status: 'active' }) };
  });

  const traitPatch = z
    .object({ status: z.enum(['confirmed', 'rejected']).optional(), value: z.string().max(200).optional() })
    .strict();

  app.patch('/api/v1/traits/:id', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id } = parseBody(idParam, req.params);
    const body = parseBody(traitPatch, req.body);
    const existing = ctx.store.traits.get(scope, id);
    if (!existing) throw new HearthError('not_found', '没有这条了解', 404);
    const t = ctx.store.traits.setStatus(scope, id, body.status ?? 'confirmed', body.value ?? existing.value);
    return t;
  });

  // ---------------- 决策 ----------------

  app.get('/api/v1/decisions', { preHandler: auth }, async (req) => ({
    items: ctx.store.memos.recent(scopeOf(req), 30),
  }));

  const chooseBody = z.object({ option: z.string().min(1).max(8), note: z.string().max(200).optional() }).strict();

  /** 主人在决策卡上选一个选项：记下选择（用户模型据此学习决策风格），并把后续交给管家执行。 */
  app.post('/api/v1/decisions/:id/choose', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id } = parseBody(idParam, req.params);
    const body = parseBody(chooseBody, req.body);
    const memo = ctx.store.memos.choose(scope, id, body.option, body.note);
    if (!memo) throw new HearthError('conflict', '这份决策已经定过了，或者不存在', 409);
    const m = memo.memo as { goal?: string; options?: Array<{ id: string; title: string }>; recommend?: string };
    const chosen = m.options?.find((o) => o.id === body.option);
    if (memo.matterId) {
      ctx.store.matters.addEvent(scope, memo.matterId, {
        actor: `member:${scope.memberId}`,
        kind: 'decision',
        summary: `主人选了 ${body.option}「${chosen?.title ?? ''}」${body.note ? `：${body.note}` : ''}`,
        data: { memoId: id, option: body.option },
      });
      ctx.store.matters.patchLedger(scope, memo.matterId, { phase: 'active', nextAction: `按主人选择执行：${chosen?.title ?? body.option}` });
    }
    // 主人没选推荐项也是一种了解：记一条决策风格证据
    ctx.store.traits.upsert(scope, {
      kind: 'decision_style',
      key: body.option === m.recommend ? '采纳管家推荐' : '会改选非推荐项',
      value: body.option === m.recommend ? '经常直接采纳管家的推荐' : '会根据自己的考虑改选',
      confidence: 0.4,
      evidence: [{ type: 'decision', ref: id, note: body.note, at: new Date().toISOString() }],
    });
    // 交给管家继续办
    const taskId = delegate(
      scope,
      `主人在决策「${m.goal ?? ''}」中选了 ${body.option}「${chosen?.title ?? ''}」${body.note ? `，补充：${body.note}` : ''}。请按这个选择继续推进${memo.matterId ? `事务 ${memo.matterId}` : ''}，需要主人确认的照常提交。`,
      `按选择推进：${m.goal ?? ''}`,
    );
    return { memo, taskId };
  });

  // ---------------- 发现 ----------------

  app.get('/api/v1/insights', { preHandler: auth }, async (req) => ({
    items: ctx.store.insights.list(scopeOf(req), { limit: 30 }),
    weights: ctx.store.insights.usefulRates(scopeOf(req)),
  }));

  const feedbackBody = z.object({ verdict: z.enum(['useful', 'useless', 'never', 'acted']) }).strict();

  app.post('/api/v1/insights/:id/feedback', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id } = parseBody(idParam, req.params);
    const { verdict } = parseBody(feedbackBody, req.body);
    mind().service.discovery.feedback(scope, id, verdict);
    return { ok: true };
  });

  /** 主人点了发现上的一个建议动作：交给管家办（后台任务）。 */
  const actBody = z.object({ action: z.number().int().min(0).max(2) }).strict();
  app.post('/api/v1/insights/:id/act', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id } = parseBody(idParam, req.params);
    const { action } = parseBody(actBody, req.body);
    const i = ctx.store.insights.get(scope, id);
    if (!i) throw new HearthError('not_found', '没有这条发现', 404);
    const a = i.actions[action];
    if (!a) throw new HearthError('not_found', '没有这个动作', 404);
    mind().service.discovery.feedback(scope, id, 'acted');
    const input = a.delegate ?? `${a.label}：${i.title}`;
    const taskId = delegate(scope, `${input}\n（来自管家的发现：${i.title}；依据：${i.evidence.map((e) => e.ref).join('、')}）`, `${a.label}：${i.title}`);
    return { taskId };
  });

  app.post('/api/v1/insights/scan', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const found = mind().service.discovery.detect(scope);
    return { found: found.length, items: found };
  });

  // ---------------- 复盘 ----------------

  app.get('/api/v1/reviews', { preHandler: auth }, async (req) => {
    const q = parseBody(
      z.object({ kind: z.enum(['matter', 'daily', 'weekly', 'monthly']).optional(), q: z.string().max(40).optional() }),
      req.query,
    );
    return { items: ctx.store.reviews.list(scopeOf(req), { ...q, limit: 50 }) };
  });

  app.post('/api/v1/reviews/run', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { kind } = parseBody(z.object({ kind: z.enum(['daily', 'weekly', 'monthly']) }).strict(), req.body);
    const review = await mind().service.reviewer.periodic(scope, kind, AbortSignal.timeout(180_000));
    return { review: review ?? null };
  });

  // ---------------- 手机敏感能力使用审计 ----------------

  const usageBody = z
    .object({
      items: z
        .array(
          z
            .object({
              capability: z.string().min(1).max(60),
              reason: z.string().max(200).optional(),
              actor: z.string().max(80),
              at: z.string().datetime(),
            })
            .strict(),
        )
        .min(1)
        .max(200),
    })
    .strict();

  app.post('/api/v1/device/usage', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { items } = parseBody(usageBody, req.body);
    for (const it of items) ctx.store.deviceUsage.add(scope, it);
    return { ok: true, count: items.length };
  });

  app.get('/api/v1/device/usage', { preHandler: auth }, async (req) => ({
    items: ctx.store.deviceUsage.recent(scopeOf(req), 200),
  }));

  // ---------------- 诊断 ----------------

  app.get('/api/v1/traces', { preHandler: auth }, async (req) => ({
    items: ctx.store.traces.recent(scopeOf(req), 20),
  }));
}
