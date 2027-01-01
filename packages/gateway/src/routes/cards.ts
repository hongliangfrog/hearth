import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';
import { ActionDispatcher } from '../cards/dispatcher.js';
import { cardFingerprint } from '../cards/service.js';

/**
 * 卡片接口（R06 M3，SPEC §10.4）。所有 scope 只从访问令牌取，绝不从请求体读 householdId/memberId。
 *   GET  /api/v1/cards?surface=today|chat&limit=     拉某版面上仍有效的卡
 *   POST /api/v1/cards/:id/actions/:index            点按钮：确定性执行（无请求体）
 *   POST /api/v1/cards/:id/dismiss                   收起（可选静默：topic/24h/until_change）
 */
export function registerCardRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  const listQuery = z
    .object({
      surface: z.enum(['today', 'chat']).default('today'),
      limit: z.coerce.number().int().min(1).max(50).default(10),
    })
    .strict();

  app.get('/api/v1/cards', { preHandler: auth }, async (req) => {
    const q = parseBody(listQuery, req.query);
    return { cards: ctx.cards.list(scopeOf(req), q.surface, q.limit) };
  });

  const actionPath = z.object({
    id: z.string().min(1).max(80),
    index: z.coerce.number().int().min(0).max(1),
  });

  app.post('/api/v1/cards/:id/actions/:index', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id, index } = parseBody(actionPath, req.params);
    const card = ctx.store.cards.get(scope, id);
    if (!card) throw new HearthError('not_found', '没有这张卡片', 404);
    return await new ActionDispatcher(ctx).run(scope, principalOf(req).tokenId, card, index);
  });

  const idPath = z.object({ id: z.string().min(1).max(80) });
  const dismissBody = z
    .object({ mute: z.enum(['topic', '24h', 'until_change']).optional() })
    .strict();

  app.post('/api/v1/cards/:id/dismiss', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id } = parseBody(idPath, req.params);
    const body = parseBody(dismissBody, req.body);
    const card = ctx.store.cards.get(scope, id);
    if (!card) throw new HearthError('not_found', '没有这张卡片', 404);
    if (body.mute) {
      const now = new Date();
      const untilAt = body.mute === '24h' ? new Date(now.getTime() + 24 * 3600_000).toISOString() : null;
      const fingerprint = body.mute === 'until_change' ? cardFingerprint(card) : null;
      ctx.store.cards.mute(scope, card.topic, body.mute, untilAt, fingerprint);
    }
    ctx.store.cards.setStatus(scope, id, 'dismissed', '已收起');
    ctx.store.audit.write({
      ...scope,
      actor: `member:${scope.memberId}`,
      action: 'card.dismiss',
      decision: 'ok',
      target: id,
      detail: { mute: body.mute ?? null, tokenId: principalOf(req).tokenId },
    });
    return { ok: true };
  });
}
