import type { FastifyInstance } from 'fastify';
import { HearthError, SUBJECT_KINDS, subjectRefSchema, type SubjectKind } from '@hearth/core';
import type { CardActionDo } from '@hearth/core';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';
import { ActionDispatcher } from '../cards/dispatcher.js';

/*
 * 专家顾问接口（R06 M7，SPEC §13.8）。照 routes/mind.ts 写，scope 一律从访问令牌取。
 *   POST /api/v1/advice                 打开（必要时生成）某对象的建议 → OpenResult
 *   GET  /api/v1/advice/:id             读某一版建议（?version= 省略取最新）→ AdviceView
 *   GET  /api/v1/advice/summary         列表页徽标（?subjects=kind:id,...，≤50）
 *   POST /api/v1/advice/:id/plan/:index 一键执行计划第 index 步的 do（复用 ActionDispatcher.runDo）
 * 未注入 AdviceService（启动没接线）时全部返回 503 advice_disabled。讨论不新增接口：
 * 客户端拿 conversationId 走现有 POST /api/v1/conversations/:id/messages。
 */

const isKind = (s: string): s is SubjectKind => (SUBJECT_KINDS as readonly string[]).includes(s);

export function registerAdviceRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };
  const service = () => {
    if (!ctx.advice) throw new HearthError('advice_disabled', '专家建议能力没有启用', 503);
    return ctx.advice;
  };

  const openBody = z
    .object({ subject: subjectRefSchema, refresh: z.boolean().optional() })
    .strict();

  app.post('/api/v1/advice', { preHandler: auth }, async (req, reply) => {
    const scope = scopeOf(req);
    const body = parseBody(openBody, req.body);
    const r = service().open(scope, body.subject, { refresh: body.refresh });
    if (!r.ok) throw new HearthError('subject_not_found', '这件事现在取不到，打不开专家建议', 404);
    const { ok: _ok, ...open } = r;
    ctx.store.audit.write({
      ...scope,
      actor: `member:${scope.memberId}`,
      action: 'advice.open',
      decision: 'ok',
      target: open.adviceId,
      detail: { refresh: body.refresh ?? false, tokenId: principalOf(req).tokenId },
    });
    reply.code(201);
    return open;
  });

  const idPath = z.object({ id: z.string().min(1).max(80) });
  const viewQuery = z.object({ version: z.coerce.number().int().min(1).max(1000).optional() }).strict();

  app.get('/api/v1/advice/:id', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id } = parseBody(idPath, req.params);
    const q = parseBody(viewQuery, req.query);
    const view = service().view(scope, id, q.version);
    if (!view) throw new HearthError('not_found', '没有这份建议', 404);
    return view;
  });

  const summaryQuery = z.object({ subjects: z.string().max(4000).default('') }).strict();

  app.get('/api/v1/advice/summary', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const q = parseBody(summaryQuery, req.query);
    const refs: Array<{ kind: SubjectKind; id: string }> = [];
    for (const token of q.subjects.split(',').map((s) => s.trim()).filter((s) => s !== '')) {
      const at = token.indexOf(':');
      if (at <= 0) continue;
      const kind = token.slice(0, at);
      const id = token.slice(at + 1).trim();
      if (id && isKind(kind)) refs.push({ kind, id });
      if (refs.length >= 50) break;
    }
    return { items: service().badges(scope, refs) };
  });

  const planPath = z.object({
    id: z.string().min(1).max(80),
    index: z.coerce.number().int().min(0).max(5),
  });

  app.post('/api/v1/advice/:id/plan/:index', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { id, index } = parseBody(planPath, req.params);
    const advice = service();
    const view = advice.view(scope, id);
    if (!view) throw new HearthError('not_found', '没有这份建议', 404);
    const step = view.current?.plan[index];
    if (!step) return { ok: false, result: '这一步不在这版建议里' };
    const doIt = step.do;
    if (!doIt) return { ok: false, result: '这一步没有可一键执行的动作，请让主人在对话里操作' };

    const dispatcher = new ActionDispatcher(ctx);
    const idem = `advice:${id}:v${String(view.version)}:${String(index)}`;
    const runOne = async (d: CardActionDo): Promise<{ ok: boolean; text: string; undo?: string }> => {
      if (d.kind === 'tool') return await dispatcher.runDo({ name: d.name, args: d.args }, scope, idem);
      return { ok: false, text: '这一步不是可一键执行的工具动作' };
    };

    if (doIt.kind === 'tool') {
      const r = await runOne(doIt);
      return { ok: r.ok, result: r.text, undo: r.undo ? [r.undo] : undefined };
    }
    if (doIt.kind === 'batch') {
      const undo: string[] = [];
      let okCount = 0;
      const fails: string[] = [];
      for (const [i, tc] of doIt.items.entries()) {
        const r = await dispatcher.runDo(tc, scope, `${idem}:${String(i)}`);
        if (r.ok) {
          okCount++;
          if (r.undo) undo.push(r.undo);
        } else fails.push(r.text);
      }
      const result = fails.length
        ? `已排好 ${String(okCount)} 条，${String(fails.length)} 条没成：${fails.join('；')}`
        : `已排好 ${String(okCount)} 条`;
      return { ok: okCount > 0, result, undo: undo.length ? undo : undefined };
    }
    return { ok: false, result: '这一步不是可一键执行的动作，请让主人在对话里操作' };
  });
}
