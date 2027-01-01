import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/*
 * 越用越准（docs/LEAP.md 第 4 节）：
 *   POST /api/v1/feedback           显式反馈：对管家日志里的一条动作说“有用 / 没用 / 别再这样”（可附一句话）
 *   POST /api/v1/feedback/signals   隐式反馈（手机批量上报）：通知被点开 / 被划掉
 *   GET  /api/v1/feedback/summary   最近 N 天的反馈汇总（“管家这周学到了什么”页）
 */

const explicitBody = z
  .object({
    targetType: z.enum(['journal', 'nudge']),
    targetId: z.string().min(1).max(64),
    signal: z.enum(['useful', 'useless', 'never']),
    note: z.string().max(300).optional(),
  })
  .strict();

const signalsBody = z
  .object({
    signals: z
      .array(
        z
          .object({
            targetType: z.enum(['outbox', 'nudge']),
            targetId: z.string().min(1).max(64),
            signal: z.enum(['opened', 'ignored']),
          })
          .strict(),
      )
      .max(200),
  })
  .strict();

const summaryQuery = z.object({ days: z.coerce.number().int().min(1).max(90).default(7) });

export function registerFeedbackRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  app.post('/api/v1/feedback', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const body = parseBody(explicitBody, req.body);
    let kind: string | null = null;
    if (body.targetType === 'journal') {
      const e = ctx.store.journal.get(scope, body.targetId);
      if (!e) throw new HearthError('not_found', '记录不存在', 404);
      kind = e.kind;
    } else {
      const n = ctx.store.nudges.get(scope.householdId, body.targetId);
      if (!n || n.ownerMemberId !== scope.memberId)
        throw new HearthError('not_found', '推送不存在', 404);
      kind = n.category;
      // 与已有的推送反馈打通：“别再这样”等于静音这一类
      ctx.store.feedback.add(scope, {
        nudgeId: n.id,
        category: n.category,
        verdict: body.signal === 'never' ? 'mute' : body.signal,
      });
    }
    const f = ctx.store.actionFeedback.add(scope, { ...body, kind });
    // “别再这样”且写了原因：直接变成一条主人要求的做事规矩，管家下次醒来就会遵守
    if (body.signal === 'never' && body.note?.trim()) {
      ctx.store.steward.addNote(scope, `主人不希望：${body.note.trim()}`, 'owner');
    }
    return { id: f.id, signal: f.signal };
  });

  app.post('/api/v1/feedback/signals', { preHandler: auth, bodyLimit: 128 * 1024 }, async (req) => {
    const scope = scopeOf(req);
    const { signals } = parseBody(signalsBody, req.body);
    let accepted = 0;
    for (const s of signals) {
      ctx.store.actionFeedback.add(scope, {
        targetType: s.targetType,
        targetId: s.targetId,
        signal: s.signal,
      });
      accepted++;
    }
    return { accepted };
  });

  app.get('/api/v1/feedback/summary', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { days } = summaryQuery.parse(req.query);
    const since = new Date(Date.now() - days * 86_400_000);
    return {
      days,
      ...ctx.store.actionFeedback.summary(scope, since),
      ignoreRate: ctx.store.actionFeedback.ignoreRate(scope, since) ?? null,
      // 最近一次每周复盘的结论（管家写在工作记录里）
      lastReview:
        ctx.store.steward.runs(scope, 50).find((r) => r.trigger.startsWith('每周复盘') && r.summary)
          ?.summary ?? null,
    };
  });
}
