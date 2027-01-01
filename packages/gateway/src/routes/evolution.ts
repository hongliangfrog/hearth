import type { FastifyInstance } from 'fastify';
import { FACT_KINDS, HearthError, sanitizeText } from '@hearth/core';
import type { FactKind } from '@hearth/core';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { deliveryStats } from '../delivery-stats.js';
import { parseBody } from '../http.js';

/*
 * E1–E6 新增接口（EVOLUTION_DESIGN §5）。全部鉴权、只访问本人作用域；未注入对应服务时返回 503。
 *   GET   /api/v1/facts、/facts/completeness、/facts/audit、/facts/:kind/:id    事实账本
 *   PATCH /api/v1/facts/:kind/:id                                                主人纠正
 *   GET   /api/v1/today                                                          核心 3 件
 *   POST  /api/v1/suggestions/:id/feedback                                       有用 / 没用 / 别再提 / 已办
 *   GET   /api/v1/privacy/uploads、DELETE /api/v1/privacy/uploads/:id            隐私面板
 *   POST  /api/v1/decisions/:id/outcome、GET /api/v1/decisions/:id/meta          决策回填与档案
 *   GET   /api/v1/exec、/exec/:id、POST /exec/:id/confirm、/exec/:id/owner-confirm、/exec/:id/cancel
 *   GET   /api/v1/delivery/stats                                                 送达时延
 */
const idParam = z.object({ id: z.string().min(1).max(80) });
const kindParam = z.object({ kind: z.enum(FACT_KINDS), id: z.string().min(1).max(80) });

export function registerEvolutionRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };
  const facts = () => {
    if (!ctx.facts) throw new HearthError('facts_disabled', '事实账本没有启用', 503);
    return ctx.facts;
  };
  const rank = () => {
    if (!ctx.rank) throw new HearthError('rank_disabled', '建议排序没有启用', 503);
    return ctx.rank;
  };
  const exec = () => {
    if (!ctx.exec) throw new HearthError('exec_disabled', '执行编排没有启用', 503);
    return ctx.exec;
  };

  // ---------------- 事实账本 ----------------
  const listQuery = z.object({
    kind: z.enum(FACT_KINDS).optional(),
    q: z.string().max(40).optional(),
    dueWithinDays: z.coerce.number().int().min(1).max(730).optional(),
    limit: z.coerce.number().int().min(1).max(100).default(50),
  });
  app.get('/api/v1/facts', { preHandler: auth }, async (req) => {
    const q = parseBody(listQuery, req.query);
    return { items: facts().query(scopeOf(req), q) };
  });
  app.get('/api/v1/facts/completeness', { preHandler: auth }, async (req) => ({
    domains: facts().completeness(scopeOf(req)),
  }));
  app.get('/api/v1/facts/audit', { preHandler: auth }, async (req) => ({
    issues: facts().audit(scopeOf(req)),
  }));
  app.get('/api/v1/facts/:kind/:id', { preHandler: auth }, async (req) => {
    const { id } = parseBody(kindParam, req.params);
    const scope = scopeOf(req);
    const f = ctx.store.facts.get(scope, id);
    if (!f) throw new HearthError('not_found', '账本里没有这条', 404);
    const matters = ctx.store.db
      .prepare<[string, string, string], { id: string; title: string; status: string; due_at: string | null }>(
        'SELECT id, title, status, due_at FROM matter WHERE household_id = ? AND owner_member_id = ? AND fact_id = ?',
      )
      .all(scope.householdId, scope.memberId, id);
    return {
      ...facts().withSources(f),
      matters: matters.map((m) => ({ id: m.id, title: m.title, status: m.status, dueAt: m.due_at })),
    };
  });
  const patchBody = z
    .object({
      title: z.string().min(1).max(120).optional(),
      dueAt: z.string().datetime().nullable().optional(),
      attrs: z.record(z.unknown()).optional(),
      confirmed: z.boolean().optional(),
      archived: z.boolean().optional(),
    })
    .strict();
  /** 主人纠正：记入日志。confirmed=true 表示“核对无误”，置信度提到 1。 */
  app.patch('/api/v1/facts/:kind/:id', { preHandler: auth }, async (req) => {
    const { id } = parseBody(kindParam, req.params);
    const body = parseBody(patchBody, req.body);
    const scope = scopeOf(req);
    const before = ctx.store.facts.get(scope, id);
    if (!before) throw new HearthError('not_found', '账本里没有这条', 404);
    const next = ctx.store.facts.update(scope, id, {
      title: body.title,
      dueAt: body.dueAt,
      attrs: body.attrs ? { ...before.attrs, ...body.attrs } : undefined,
      confidence: body.confirmed ? 1 : undefined,
      verifiedAt: body.confirmed ? new Date().toISOString() : undefined,
      status: body.archived ? 'archived' : undefined,
    });
    ctx.store.journal.add(scope, {
      actor: `member:${scope.memberId}`,
      kind: 'capture',
      summary: `纠正了账本：${sanitizeText(before.title)}`,
      undo: {
        type: 'fact_patch',
        factId: id,
        before: {
          title: before.title,
          dueAt: before.dueAt,
          attrs: before.attrs,
          confidence: before.confidence,
          verifiedAt: before.verifiedAt,
          status: before.status,
        },
      },
    });
    return next ? facts().withSources(next) : before;
  });

  // ---------------- 今天与候选池 ----------------
  app.get('/api/v1/today', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const view = rank().today(scope);
    const doing = ctx.store.matters.listByPhase(scope, 'active', 5);
    return {
      top: view.top.map((s) => ({
        id: s.id,
        origin: s.origin,
        title: s.title,
        payload: s.payload,
        dueAt: s.dueAt,
        score: s.score,
        status: s.status,
      })),
      more: view.more,
      doing: doing.map((m) => ({ id: m.id, title: m.title, nextAction: m.nextAction, dueAt: m.dueAt })),
    };
  });
  const feedbackBody = z.object({ verdict: z.enum(['useful', 'useless', 'mute', 'acted']) }).strict();
  app.post('/api/v1/suggestions/:id/feedback', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    const { verdict } = parseBody(feedbackBody, req.body);
    if (!rank().feedback(scopeOf(req), id, verdict)) throw new HearthError('not_found', '没有这条建议', 404);
    return { ok: true };
  });

  // ---------------- 隐私面板 ----------------
  const hoursQuery = z.object({ hours: z.coerce.number().int().min(1).max(168).default(24) });
  app.get('/api/v1/privacy/uploads', { preHandler: auth }, async (req) => {
    const { hours } = parseBody(hoursQuery, req.query);
    const items = ctx.store.lifeEvents.recent(scopeOf(req), hours, 100).map((e) => ({
      id: e.id,
      source: e.source,
      tier: e.tier,
      title: e.title,
      preview: sanitizeText(e.body).slice(0, 80),
      at: e.createdAt,
    }));
    return { items };
  });
  app.delete('/api/v1/privacy/uploads/:id', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    if (!ctx.store.lifeEvents.delete(scopeOf(req), id)) throw new HearthError('not_found', '没有这条上行记录', 404);
    return { ok: true };
  });

  // ---------------- 决策回填与档案 ----------------
  const outcomeBody = z
    .object({
      actual: z.string().min(1).max(200),
      satisfaction: z.number().int().min(1).max(5).optional(),
      note: z.string().max(200).optional(),
    })
    .strict();
  app.post('/api/v1/decisions/:id/outcome', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    const body = parseBody(outcomeBody, req.body);
    if (!ctx.store.memos.setOutcome(scopeOf(req), id, { ...body, at: new Date().toISOString() }))
      throw new HearthError('not_found', '没有这份决策', 404);
    return { ok: true };
  });
  app.get('/api/v1/decisions/:id/meta', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    const meta = ctx.store.memos.meta(scopeOf(req), id);
    if (!meta) throw new HearthError('not_found', '没有这份决策', 404);
    return meta;
  });

  // ---------------- 执行回执 ----------------
  app.get('/api/v1/exec', { preHandler: auth }, async (req) => ({
    items: ctx.store.exec.recent(scopeOf(req), 20),
  }));
  app.get('/api/v1/exec/:id', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    const plan = ctx.store.exec.get(scopeOf(req), id);
    if (!plan) throw new HearthError('not_found', '没有这个执行计划', 404);
    return plan;
  });
  app.post('/api/v1/exec/:id/confirm', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    const plan = await exec().confirm(scopeOf(req), id);
    if (!plan) throw new HearthError('not_found', '没有这个执行计划', 404);
    return plan;
  });
  app.post('/api/v1/exec/:id/owner-confirm', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    const plan = await exec().ownerConfirm(scopeOf(req), id);
    if (!plan) throw new HearthError('not_found', '没有这个执行计划', 404);
    return plan;
  });
  app.post('/api/v1/exec/:id/cancel', { preHandler: auth }, async (req) => {
    const { id } = parseBody(idParam, req.params);
    exec().cancel(scopeOf(req), id);
    return { ok: true };
  });

  // ---------------- 送达时延 ----------------
  app.get('/api/v1/delivery/stats', { preHandler: auth }, async () => ({
    delivery: deliveryStats.summary(),
  }));
}

export type { FactKind };
