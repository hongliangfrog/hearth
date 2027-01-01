import { deliveryStats } from '../delivery-stats.js';
import type { FastifyInstance } from 'fastify';
import { HearthError, sanitizeText } from '@hearth/core';
import { buildBriefing, matterSteps } from '@hearth/butler';
import type { Briefing } from '@hearth/butler';
import { CAPABILITIES, DOMAIN_LABEL, SOURCES, TIERS } from '@hearth/goals';
import type { GoalView } from '@hearth/goals';
import { PERSONA_FIELDS, personaCategory, readPersona } from '@hearth/mcp-server';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

const idParam = z.object({ id: z.string().min(1).max(80) });

/**
 * 日志 actor → 中文来源（docs/ENTERPRISE_ROUNDS.md R2.3）。
 * butler：规则识别（短信、通知、分享自动整理）；engine:butler-think：管家后台工作（自主醒来或交代的任务）；
 * engine:其他：管家（对话或自主，引擎相同时无法区分）；member:：你自己；system：定时任务。
 */
export function journalSource(actor: string | undefined): string {
  if (!actor || actor === 'butler') return '自动识别';
  if (actor === 'system') return '定时任务';
  if (actor.startsWith('member:')) return '你自己';
  if (actor === 'engine:butler-think') return '管家后台';
  if (actor.startsWith('engine:')) return '管家';
  return actor;
}

/**
 * 管家相关接口（docs/BUTLER_VISION.md、docs/NEXT_ITERATION.md）：
 * 信号上报、事务、简报、推送反馈、情境、记账、目标宪章、能力、家庭档案、入职。
 */
export function registerButlerRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  // ---------------- 信号 ----------------

  const signalsBody = z
    .object({
      signals: z
        .array(
          z
            .object({
              sourceId: z.string().min(1).max(200),
              source: z.enum(['sms', 'notification', 'share', 'manual']),
              sender: z.string().max(200).optional(),
              title: z.string().max(500).optional(),
              text: z.string().min(1).max(5000),
              receivedAt: z.string().datetime(),
            })
            .strict(),
        )
        .min(1)
        .max(200),
    })
    .strict();

  /** 手机批量上报信号（幂等：按设备 + 来源 + 来源 ID 去重）。 */
  app.post('/api/v1/signals', { preHandler: auth, bodyLimit: 2 * 1024 * 1024 }, async (req) => {
    const p = principalOf(req);
    const { signals } = parseBody(signalsBody, req.body);
    const result = ctx.butler.ingestor.ingest(
      { householdId: p.householdId, memberId: p.memberId },
      p.tokenId,
      signals,
    );
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'signals.ingest',
      decision: 'ok',
      detail: {
        accepted: result.accepted,
        duplicates: result.duplicates,
        dropped: result.dropped,
        matters: result.matters.length,
      },
    });
    // 同时写入观察流（docs/STEWARD.md 第 3 节）：规则只是快速通道，管家自己再看一遍，
    // 从中发现规则覆盖不到的事。验证码已在入口丢弃；原文按资料处理。
    if (ctx.steward?.enabled) {
      const scope = { householdId: p.householdId, memberId: p.memberId };
      const known = new Set(result.matters.map((m) => m.title));
      for (const s of signals) {
        if (/验证码|校验码|动态码/.test(s.text)) continue;
        ctx.store.observations.add(scope, {
          source:
            s.source === 'notification' ? 'notification' : s.source === 'sms' ? 'sms' : 'share',
          kind: s.source,
          title: s.title ?? s.sender ?? null,
          body: s.text,
          meta: { sender: s.sender, handledByRules: known.size > 0 },
          dedupeKey: `sig:${s.sourceId}`,
          occurredAt: s.receivedAt,
        });
      }
    }
    return result;
  });

  // ---------------- 情境 ----------------

  const presenceBody = z.object({ atHome: z.boolean() }).strict();
  app.put('/api/v1/presence', { preHandler: auth }, async (req) => {
    const { atHome } = parseBody(presenceBody, req.body);
    const advanced = ctx.butler.engine.onPresence(scopeOf(req), atHome);
    if (advanced > 0) void ctx.butler.engine.deliverDue();
    return { atHome, advanced };
  });

  // ---------------- 事务 ----------------

  const mattersQuery = z.object({
    status: z.enum(['open', 'done', 'dismissed', 'all']).default('open'),
    kind: z.string().max(40).optional(),
  });
  app.get('/api/v1/matters', { preHandler: auth }, async (req) => {
    const q = mattersQuery.parse(req.query);
    const scope = scopeOf(req);
    const matters = ctx.store.matters.list(scope, { status: q.status, kind: q.kind });
    return { matters: matters.map((m) => ({ ...m, goals: ctx.store.matterGoals.goalsOf(m.id) })) };
  });

  const matterPatch = z.object({ status: z.enum(['open', 'done', 'dismissed']) }).strict();
  app.patch('/api/v1/matters/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { status } = parseBody(matterPatch, req.body);
    const scope = scopeOf(req);
    const m = ctx.store.matters.setStatus(scope, id, status);
    if (!m) throw new HearthError('not_found', '事务不存在', 404);
    if (status === 'open') ctx.butler.engine.plan(scope, m);
    else ctx.store.nudges.cancelForMatter(id);
    return m;
  });

  const stepBody = z.object({ index: z.number().int().min(0).max(9), done: z.boolean() }).strict();
  /** 勾选事务的一步（V6）。全部勾完自动结案。 */
  app.post('/api/v1/matters/:id/steps', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { index, done } = parseBody(stepBody, req.body);
    const scope = scopeOf(req);
    const m = ctx.store.matters.get(scope, id);
    if (!m) throw new HearthError('not_found', '事务不存在', 404);
    const steps = matterSteps(m);
    const step = steps[index];
    if (!step) throw new HearthError('not_found', '没有这一步', 404);
    step.done = done;
    ctx.store.db
      .prepare('UPDATE matter SET fields_json = ?, updated_at = ? WHERE id = ?')
      .run(JSON.stringify({ ...m.fields, steps }), new Date().toISOString(), m.id);
    let next = ctx.store.matters.get(scope, id) ?? m;
    if (steps.every((s) => s.done) && next.status === 'open') {
      next = ctx.store.matters.setStatus(scope, id, 'done') ?? next;
      ctx.store.nudges.cancelForMatter(id);
      ctx.store.journal.add(scope, {
        actor: `member:${scope.memberId}`,
        kind: 'matter.closed',
        summary: `全部步骤完成：${next.title}`,
        matterId: id,
        undo: { type: 'matter_close', matterId: id },
      });
    }
    return { ...next, steps };
  });

  // ---------------- 决定卡片（docs/TAKEOVER.md B7） ----------------

  interface Decision {
    question: string;
    options: string[];
    suggest?: string | null;
    chosen?: string;
    chosenAt?: string;
  }
  const decideBody = z.object({ option: z.string().min(1).max(40) }).strict();
  /**
   * 你对「等你决定」的事务做出选择：写回事务、恢复推进、记录进展。
   * 决定卡片来自 matter_decide 工具（MCP）或管家推送。
   */
  app.post('/api/v1/matters/:id/decide', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { option } = parseBody(decideBody, req.body);
    const scope = scopeOf(req);
    const m = ctx.store.matters.get(scope, id);
    if (!m) throw new HearthError('not_found', '事务不存在', 404);
    const decision = m.fields['decision'] as Decision | undefined;
    if (m.status !== 'open' || m.phase !== 'decide' || !decision)
      throw new HearthError('conflict', '这件事现在不需要你决定', 409);
    if (!decision.options.includes(option))
      throw new HearthError('invalid_option', `可选：${decision.options.join(' / ')}`, 422);

    const next = ctx.store.matters.patchLedger(scope, id, {
      phase: 'active',
      waitingOn: null,
      nextAction: `已选「${option}」，继续推进`,
    });
    if (!next) throw new HearthError('not_found', '事务不存在', 404);
    const chosen = {
      ...decision,
      chosen: option,
      chosenAt: new Date().toISOString(),
    };
    ctx.store.db
      .prepare('UPDATE matter SET fields_json = ?, updated_at = ? WHERE id = ?')
      .run(JSON.stringify({ ...next.fields, decision: chosen }), new Date().toISOString(), id);
    ctx.store.matters.addEvent(scope, id, {
      actor: `member:${scope.memberId}`,
      kind: 'decided',
      summary: `你选了「${option}」`,
      data: { question: decision.question, option, suggest: decision.suggest ?? null },
    });
    ctx.store.journal.add(scope, {
      actor: `member:${scope.memberId}`,
      kind: 'matter.progress',
      summary: `你决定了：${m.title} —— ${option}`,
      matterId: id,
    });
    // 收起「等你决定」的推送（已投放的标记处理完，待投放的取消）
    for (const n of ctx.store.nudges.active(scope, new Date(), 50)) {
      if (n.matterId === id && n.category === 'matter.decide')
        ctx.store.nudges.setStatus(scope, n.id, 'acted');
    }
    ctx.butler.engine.plan(scope, next);
    return { ...next, decision: chosen };
  });

  // ---------------- 简报与推送 ----------------

  app.get('/api/v1/briefing', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    // 简报是给主人看的：出口处统一净化，剔掉标题/正文里的内部编号与标记（R06 M2）。
    const raw = buildBriefing(ctx.store, scope, ctx.household.timezone);
    const maybe = (v: string | null): string | null => (v === null ? v : sanitizeText(v));
    const briefing: Briefing = {
      ...raw,
      headline: sanitizeText(raw.headline),
      items: raw.items.map((it) => ({
        ...it,
        title: sanitizeText(it.title),
        detail: maybe(it.detail),
        why: maybe(it.why),
        steps: it.steps.map((s) => ({ ...s, title: sanitizeText(s.title) })),
      })),
      agenda: raw.agenda.map((a) => ({
        ...a,
        title: sanitizeText(a.title),
        location: maybe(a.location),
      })),
      yesterday: raw.yesterday
        ? { ...raw.yesterday, summary: sanitizeText(raw.yesterday.summary) }
        : null,
      spending: raw.spending
        ? { ...raw.spending, topCategory: maybe(raw.spending.topCategory) }
        : null,
    };
    const loose = ctx.store.nudges
      .active(scope, new Date(), 20)
      .filter((n) => n.matterId === null)
      .map((n) => ({
        id: n.id,
        category: n.category,
        tier: n.tier,
        title: sanitizeText(n.title),
        body: sanitizeText(n.body),
        actions: n.actions,
        createdAt: n.createdAt,
      }));
    return { ...briefing, alerts: loose, focusGoals: ctx.butler.goals.focus().map(goalSummary) };
  });

  const feedbackBody = z
    .object({
      verdict: z.enum(['useful', 'useless', 'mute', 'acted', 'dismissed']),
    })
    .strict();
  /** 推送反馈：有用 / 没用 / 别再提醒这类；acted / dismissed 记录处理结果。 */
  app.post('/api/v1/nudges/:id/feedback', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { verdict } = parseBody(feedbackBody, req.body);
    const scope = scopeOf(req);
    const nudge = ctx.store.nudges.get(scope.householdId, id);
    if (!nudge || nudge.ownerMemberId !== scope.memberId)
      throw new HearthError('not_found', '推送不存在', 404);
    if (verdict === 'acted' || verdict === 'dismissed') {
      ctx.store.nudges.setStatus(scope, id, verdict);
    } else {
      ctx.store.feedback.add(scope, { nudgeId: id, category: nudge.category, verdict });
      if (verdict !== 'useful') ctx.store.nudges.setStatus(scope, id, 'dismissed');
    }
    return { ok: true };
  });

  const snoozeBody = z.object({ until: z.enum(['1h', 'tonight', 'tomorrow']) }).strict();
  /** 稍后提醒：推送从今天页收起，到时间重新出现（并按档位再推一次）。 */
  app.post('/api/v1/nudges/:id/snooze', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { until } = parseBody(snoozeBody, req.body);
    const at = ctx.butler.engine.snoozeUntil(until);
    const n = ctx.store.nudges.snooze(scopeOf(req), id, at);
    if (!n) throw new HearthError('not_found', '推送不存在', 404);
    return { id: n.id, notBefore: n.notBefore };
  });

  // ---------------- 随手交给管家 ----------------

  const captureBody = z
    .object({
      text: z.string().trim().min(1).max(5000),
      source: z.enum(['share', 'manual']).default('share'),
    })
    .strict();
  /** 分享或快速记录的一段文字：能识别的照常处理，识别不了的变成待办。 */
  app.post('/api/v1/capture', { preHandler: auth, bodyLimit: 64 * 1024 }, async (req) => {
    const p = principalOf(req);
    const { text, source } = parseBody(captureBody, req.body);
    const result = ctx.butler.ingestor.capture(
      { householdId: p.householdId, memberId: p.memberId },
      p.tokenId,
      { text, source },
    );
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'butler.capture',
      decision: 'ok',
      target: result.matter?.id,
      detail: { kind: result.kind, source },
    });
    refineInBackground({ householdId: p.householdId, memberId: p.memberId }, result);
    return result;
  });

  /** 规则只认成“待办”的，交给模型在后台细化（标题、期限、金额）；不阻塞响应。 */
  const refineInBackground = (
    scope: { householdId: string; memberId: string },
    result: { kind: string; matter?: { id: string } },
  ) => {
    const smart = ctx.butler.smart;
    if (!smart || result.kind !== 'todo' || !result.matter) return;
    const id = result.matter.id;
    void smart
      .refine(scope, id)
      .catch((err: unknown) => ctx.logger.warn({ err, matter: id }, '模型细化事务失败'));
  };

  // ---------------- 图片交给管家 ----------------

  const imageBody = z
    .object({
      /** base64（不含 data: 前缀） */
      data: z
        .string()
        .min(100)
        .max(8 * 1024 * 1024),
      mimeType: z.enum(['image/jpeg', 'image/png', 'image/webp']),
      /** 主人附带的一句话，例如“这是孩子的数学卷子” */
      note: z.string().max(500).optional(),
    })
    .strict();

  /**
   * 图片交给管家（docs/STATUS.md 第 4 章“多模态”）：
   * 图片经模型网关交给支持视觉的模型转写成文字（图片一律按私有处理，只会走家里或手机上的模型），
   * 转写结果再走“随手交给管家”的识别流程。没有可用的视觉模型时如实返回。
   */
  app.post(
    '/api/v1/capture/image',
    { preHandler: auth, bodyLimit: 10 * 1024 * 1024 },
    async (req) => {
      const p = principalOf(req);
      const scope = scopeOf(req);
      const body = parseBody(imageBody, req.body);
      const prompt =
        '[hearth:private]\n请把这张图片里对家庭事务有用的信息如实转写成中文纯文本：' +
        '票据写明商户、金额、日期；通知写明要做的事和截止时间；报告写明项目和异常指标；作业或试卷写明题目、答案和批改结果。' +
        '看不清的写“看不清”，不要猜测，不要加评论。' +
        (body.note ? `\n主人的说明：${body.note}` : '');
      let res;
      try {
        res = await ctx.modelGateway.chatCompletions(
          { householdId: p.householdId, memberId: p.memberId, engineId: null },
          {
            // 有专门的视觉别名时用它（例如千问视觉），否则用家里的模型
            model: 'hearth-vision' in ctx.models.config.aliases ? 'hearth-vision' : 'hearth-local',
            stream: false,
            messages: [
              {
                role: 'user',
                content: [
                  { type: 'text', text: prompt },
                  {
                    type: 'image_url',
                    image_url: { url: `data:${body.mimeType};base64,${body.data}` },
                  },
                ],
              },
            ],
          },
          { priority: 'interactive', signal: AbortSignal.timeout(180_000) },
        );
      } catch (err) {
        if (err instanceof HearthError && err.status === 503) {
          throw new HearthError(
            'no_vision_model',
            '还没有能看懂图片的模型。请在 config/models.yaml 中添加一个 vision: true 的模型（家里的 qwen2.5-vl，或千问 qwen-vl-plus），并配置 hearth-vision 别名',
            503,
          );
        }
        throw err;
      }
      if (res.status !== 200 || typeof res.body !== 'string') {
        throw new HearthError('vision_failed', '图片识别失败，请稍后再试', 502);
      }
      const text = (
        JSON.parse(res.body) as { choices?: Array<{ message?: { content?: string } }> }
      ).choices?.[0]?.message?.content?.trim();
      if (!text) throw new HearthError('vision_empty', '没有从图片里识别出文字', 422);
      const result = ctx.butler.ingestor.capture(scope, p.tokenId, {
        text: body.note ? `${body.note}\n${text}` : text,
        source: 'share',
      });
      ctx.store.audit.write({
        householdId: p.householdId,
        memberId: p.memberId,
        actor: `member:${p.memberId}`,
        action: 'butler.capture_image',
        decision: 'ok',
        target: result.matter?.id,
        zone: res.route.zone,
        provider: res.route.provider,
        model: res.route.model,
        detail: { kind: result.kind },
      });
      refineInBackground(scope, result);
      return { ...result, transcript: text };
    },
  );

  // ---------------- 手机通知收件箱 ----------------

  const outboxQuery = z.object({ since: z.string().datetime().optional() });
  /**
   * 手机拉取要弹出的通知（管家推送、提醒到点、交代的事办完）。since 为上次拿到的最后一条的 createdAt；
   * 首次拉取（没有 since）只返回最近 1 天的，避免新装的手机一次弹出一堆旧通知。
   */
  app.get('/api/v1/outbox', { preHandler: auth }, async (req) => {
    const { since } = outboxQuery.parse(req.query);
    const items = ctx.store.outbox.since(scopeOf(req), since);
    // R08 E1 观测点：写入到被手机拉走的最大时延（首次拉取会带上 1 天的旧通知，不计）
    if (since && items.length > 0) {
      const now = Date.now();
      const maxLagMs = Math.max(...items.map((i) => now - Date.parse(i.createdAt)));
      ctx.logger.info({ count: items.length, maxLagMs }, '收件箱送达');
      deliveryStats.record(maxLagMs);
    }
    return { items, cursor: items.at(-1)?.createdAt ?? since ?? null };
  });

  // ---------------- 管家日志 ----------------

  const journalQuery = z.object({ days: z.coerce.number().int().min(1).max(90).default(7) });
  app.get('/api/v1/journal', { preHandler: auth }, async (req) => {
    const { days } = journalQuery.parse(req.query);
    const to = new Date();
    const from = new Date(to.getTime() - days * 86_400_000);
    // R2.3：每条附上中文来源，主人一眼看出是谁做的
    const scope = scopeOf(req);
    const list = ctx.store.journal.list(scope, from, to, 300);
    // 每条附上主人给过的反馈（L4.1），界面回显按钮状态
    const verdicts = ctx.store.actionFeedback.verdicts(
      scope,
      'journal',
      list.map((e) => e.id),
    );
    const entries = list.map((e) => ({
      ...e,
      source: journalSource(e.actor),
      verdict: verdicts.get(e.id) ?? null,
    }));
    return { days, entries };
  });

  app.delete('/api/v1/mutes/:category', { preHandler: auth }, async (req, reply) => {
    const { id } = z
      .object({ category: z.string().max(80) })
      .transform((v) => ({ id: v.category }))
      .parse(req.params);
    ctx.store.feedback.unmute(scopeOf(req), id);
    return reply.status(204).send();
  });

  // ---------------- 记账 ----------------

  const financeQuery = z.object({ days: z.coerce.number().int().min(1).max(366).default(30) });
  app.get('/api/v1/finance/summary', { preHandler: auth }, async (req) => {
    const { days } = financeQuery.parse(req.query);
    const scope = scopeOf(req);
    const to = new Date();
    const from = new Date(to.getTime() - days * 86_400_000);
    return {
      days,
      ...ctx.store.finance.summary(scope, from, to),
      recent: ctx.store.finance.list(scope, from, to, 50),
    };
  });

  // ---------------- 目标宪章 ----------------

  app.get('/api/v1/goals', { preHandler: auth }, async () => {
    const counts = ctx.store.matterGoals.counts(ctx.household.id);
    return {
      maxFocus: ctx.butler.goals.maxFocus,
      domains: DOMAIN_LABEL,
      goals: ctx.butler.goals
        .all()
        .map((g) => ({ ...goalSummary(g), activity: counts.get(g.id) ?? { open: 0, done: 0 } })),
    };
  });

  const tierBody = z.object({ tier: z.enum(TIERS).nullable() }).strict();
  /** 调整目标层级（仅管理员）。tier 为 null 表示恢复宪章中的默认值。 */
  app.put('/api/v1/goals/:id/tier', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    requireAdmin(ctx, p.memberId);
    const { id } = idParam.parse(req.params);
    const { tier } = parseBody(tierBody, req.body);
    const goal = ctx.butler.goals.get(id);
    if (!goal) throw new HearthError('not_found', '目标不存在', 404);
    if (tier === null) {
      ctx.store.goalOverrides.clear(ctx.household.id, id);
    } else {
      if (tier === 'focus' && !ctx.butler.goals.canSetFocus(id)) {
        throw new HearthError(
          'focus_limit',
          `重点目标最多 ${ctx.butler.goals.maxFocus} 个，请先把一个重点目标降为守望`,
          409,
        );
      }
      if (tier !== 'dormant' && goal.missing.length > 0) {
        throw new HearthError(
          'capability_missing',
          `这个目标需要的能力还没有达标：${goal.missing.map((m) => m.label).join('、')}`,
          409,
        );
      }
      ctx.store.goalOverrides.set(ctx.household.id, id, tier, `member:${p.memberId}`);
    }
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'goal.tier',
      decision: 'ok',
      target: id,
      detail: { tier },
    });
    return goalSummary(ctx.butler.goals.get(id) ?? goal);
  });

  // ---------------- 能力 ----------------

  // 目标所需的服务端能力（与“感官与双手”的 /api/v1/capabilities 区分）
  app.get('/api/v1/goals/capabilities', { preHandler: auth }, async () => ({
    capabilities: ctx.butler.capabilities.all(),
    wakeable: ctx.butler.goals.wakeable().map(goalSummary),
  }));

  // ---------------- 家庭档案与入职 ----------------

  // 家庭档案不含个人画像（persona:<成员>，每人只看自己的，见 /api/v1/persona）
  const householdFacts = () =>
    ctx.store.profile.all(ctx.household.id).filter((f) => !f.category.startsWith('persona:'));

  app.get('/api/v1/profile', { preHandler: auth }, async () => ({
    facts: householdFacts(),
  }));

  // ---------------- 管家眼中的我（docs/BENCHMARK.md T2） ----------------

  // 路径叫 portrait（画像），与“管家人设”（settings.persona：管家自己的名字和风格）区分
  app.get('/api/v1/portrait', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const facts = readPersona(ctx.store, p.householdId, p.memberId);
    return {
      fields: PERSONA_FIELDS.map((field) => ({
        field,
        value: facts.find((f) => f.field === field)?.value ?? '',
      })),
    };
  });

  const personaBody = z
    .object({
      fields: z
        .array(z.object({ field: z.enum(PERSONA_FIELDS), value: z.string().max(200) }).strict())
        .max(20),
    })
    .strict();
  /** 主人修改“管家眼中的我”：只能改自己的。 */
  app.put('/api/v1/portrait', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const { fields } = parseBody(personaBody, req.body);
    ctx.store.profile.set(
      p.householdId,
      fields.map((f) => ({ category: personaCategory(p.memberId), key: f.field, value: f.value })),
    );
    const facts = readPersona(ctx.store, p.householdId, p.memberId);
    return {
      fields: PERSONA_FIELDS.map((field) => ({
        field,
        value: facts.find((f) => f.field === field)?.value ?? '',
      })),
    };
  });

  const profileBody = z
    .object({
      facts: z
        .array(
          z
            .object({
              category: z.string().min(1).max(40),
              key: z.string().min(1).max(60),
              value: z.string().max(500),
            })
            .strict(),
        )
        .max(200),
    })
    .strict();
  app.put('/api/v1/profile', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    requireAdmin(ctx, p.memberId);
    const { facts } = parseBody(profileBody, req.body);
    // 家庭档案接口不能改个人画像
    ctx.store.profile.set(
      ctx.household.id,
      facts.filter((f) => !f.category.startsWith('persona:')),
    );
    return { facts: householdFacts() };
  });

  app.get('/api/v1/onboarding', { preHandler: auth }, async () => {
    const state = ctx.store.onboarding.get(ctx.household.id);
    // 按重点目标与守望目标汇总需要的信息来源，供手机端逐项请求权限
    const needed = new Map<string, string[]>();
    for (const g of ctx.butler.goals.all()) {
      if (g.effectiveTier === 'dormant') continue;
      for (const s of g.sources) needed.set(s, [...(needed.get(s) ?? []), g.title]);
    }
    return {
      ...state,
      sources: [...needed.entries()].map(([id, goals]) => ({
        id,
        label: SOURCES[id] ?? id,
        goals,
      })),
    };
  });

  const onboardingBody = z
    .object({ step: z.enum(['profile', 'goals', 'permissions', 'done']) })
    .strict();
  app.put('/api/v1/onboarding', { preHandler: auth }, async (req) => {
    const { step } = parseBody(onboardingBody, req.body);
    ctx.store.onboarding.set(ctx.household.id, step);
    return ctx.store.onboarding.get(ctx.household.id);
  });
}

function goalSummary(g: GoalView) {
  return {
    id: g.id,
    title: g.title,
    why: g.why ?? null,
    domain: g.domain,
    owner: g.owner,
    declaredTier: g.declaredTier,
    effectiveTier: g.effectiveTier,
    does: g.does,
    sources: g.sources,
    requires: g.requires.map((r) => ({ id: r, label: CAPABILITIES[r]?.label ?? r })),
    missing: g.missing.map((m) => ({ id: m.id, label: m.label, stage: m.stage, score: m.score })),
    canWake: g.canWake,
    report: g.report,
  };
}

function requireAdmin(ctx: AppContext, memberId: string): void {
  const member = ctx.store.households.getMember(memberId);
  if (member?.role !== 'admin') throw new HearthError('forbidden', '只有管理员可以执行此操作', 403);
}
