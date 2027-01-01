import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import { capabilityCatalog } from '@hearth/mcp-server';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';
import { extractImage } from '../vision/extract.js';
import { factsFromVision } from '../vision/to-facts.js';
import { ingestLifeEvent } from '../ingest/index.js';
import type { VisionCall } from '../media.js';

/*
 * 感官与双手（docs/STEWARD.md）：
 *   PUT  /api/v1/device/manifest          手机上报能力清单
 *   GET  /api/v1/capabilities             能力目录 + 授权状态
 *   PUT  /api/v1/capabilities/:id         主人打开 / 关闭一项能力
 *   POST /api/v1/observations             手机上报观察（文字）
 *   POST /api/v1/observations/image       手机上报截图等图片，转写成文字后作为观察
 *   GET  /api/v1/device/commands          手机领取管家要它执行的动作
 *   POST /api/v1/device/commands/:id      手机回传执行结果
 *   GET  /api/v1/steward                  管家在想什么：工作记录、做事规矩、约好的时间
 *   DELETE /api/v1/steward/notes/:id      主人删掉一条规矩
 */

const idParam = z.object({ id: z.string().min(1).max(80) });

const jsonSchemaObject = z
  .record(z.unknown())
  .refine(
    (s) => s['type'] === 'object' || s['type'] === undefined,
    'params 必须是 object 类型的 JSON Schema',
  );

const manifestBody = z
  .object({
    capabilities: z
      .array(
        z
          .object({
            id: z.string().regex(/^[a-z][a-z0-9_]{1,31}$/),
            kind: z.enum(['sense', 'tool', 'both']),
            title: z.string().min(1).max(40),
            description: z.string().min(1).max(300),
            permitted: z.boolean(),
            actions: z
              .array(
                z
                  .object({
                    name: z.string().regex(/^[a-z][a-z0-9_]{1,31}$/),
                    description: z.string().min(1).max(300),
                    risk: z.enum(['read', 'write', 'external']),
                    params: jsonSchemaObject.default({ type: 'object', properties: {} }),
                  })
                  .strict(),
              )
              .max(20)
              .default([]),
          })
          .strict(),
      )
      .max(50),
  })
  .strict();

const observationsBody = z
  .object({
    observations: z
      .array(
        z
          .object({
            source: z.string().regex(/^[a-z][a-z0-9_]{1,31}$/),
            kind: z.string().min(1).max(40),
            title: z.string().max(300).optional(),
            body: z.string().min(1).max(8000),
            meta: z.record(z.unknown()).optional(),
            dedupeKey: z.string().max(200).optional(),
            occurredAt: z.string().datetime().optional(),
          })
          .strict(),
      )
      .min(1)
      .max(100),
  })
  .strict();

const imageBody = z
  .object({
    source: z
      .string()
      .regex(/^[a-z][a-z0-9_]{1,31}$/)
      .default('screenshot'),
    data: z
      .string()
      .min(100)
      .max(8 * 1024 * 1024),
    mimeType: z.enum(['image/jpeg', 'image/png', 'image/webp']),
    dedupeKey: z.string().max(200).optional(),
    occurredAt: z.string().datetime().optional(),
  })
  .strict();

const commandResult = z.object({ ok: z.boolean(), text: z.string().max(8000) }).strict();

export function registerAccessRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  // ---------------- 能力清单与授权 ----------------

  app.put('/api/v1/device/manifest', { preHandler: auth, bodyLimit: 256 * 1024 }, async (req) => {
    const p = principalOf(req);
    const { capabilities } = parseBody(manifestBody, req.body);
    ctx.store.deviceManifests.put(scopeOf(req), p.tokenId, capabilities);
    return { capabilities: capabilityCatalog(ctx.store, scopeOf(req)) };
  });

  app.get('/api/v1/capabilities', { preHandler: auth }, async (req) => ({
    capabilities: capabilityCatalog(ctx.store, scopeOf(req)),
  }));

  const grantBody = z.object({ enabled: z.boolean() }).strict();
  app.put('/api/v1/capabilities/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { enabled } = parseBody(grantBody, req.body);
    const scope = scopeOf(req);
    const cap = capabilityCatalog(ctx.store, scope).find((c) => c.id === id);
    if (!cap) throw new HearthError('not_found', '没有这项能力（手机可能还没上报）', 404);
    if (enabled && cap.state === 'coming_soon')
      throw new HearthError('not_ready', '这项能力还没做好', 409);
    ctx.store.grants.set(scope, id, enabled);
    ctx.store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: enabled ? 'capability.grant' : 'capability.revoke',
      decision: 'ok',
      target: id,
    });
    ctx.store.journal.add(scope, {
      actor: `member:${scope.memberId}`,
      kind: 'capture',
      summary: `${enabled ? '给管家开启了' : '收回了'}「${cap.title}」`,
    });
    return capabilityCatalog(ctx.store, scope).find((c) => c.id === id);
  });

  // ---------------- 观察流 ----------------

  app.post(
    '/api/v1/observations',
    { preHandler: auth, bodyLimit: 2 * 1024 * 1024 },
    async (req) => {
      const scope = scopeOf(req);
      const { observations } = parseBody(observationsBody, req.body);
      const enabled = new Set(
        capabilityCatalog(ctx.store, scope)
          .filter((c) => c.state === 'enabled')
          .map((c) => c.id),
      );
      let accepted = 0;
      let rejected = 0;
      for (const o of observations) {
        // 只收主人开启的感官；关掉后手机即使还在发也不收
        if (!enabled.has(o.source)) {
          rejected++;
          continue;
        }
        if (ctx.store.observations.add(scope, o)) {
          accepted++;
          // E3-03：观察也先落 life_event（统一入口），响应结构不变
          ingestLifeEvent({ store: ctx.store, logger: ctx.logger, facts: ctx.facts }, scope, {
            source: 'observation',
            sourceId: o.dedupeKey ?? `obs:${Date.now()}:${accepted}`,
            title: o.title ?? o.kind,
            body: o.body,
            extractor: 'rule',
            occurredAt: o.occurredAt,
          });
        }
      }
      return { accepted, rejected };
    },
  );

  /** 截图等图片：交给视觉模型转写成文字，再作为观察。图片本身不保存。 */
  app.post(
    '/api/v1/observations/image',
    { preHandler: auth, bodyLimit: 10 * 1024 * 1024 },
    async (req) => {
      const p = principalOf(req);
      const scope = scopeOf(req);
      const body = parseBody(imageBody, req.body);
      const cap = capabilityCatalog(ctx.store, scope).find((c) => c.id === body.source);
      if (cap?.state !== 'enabled')
        throw new HearthError(
          'capability_disabled',
          `没有开启「${cap?.title ?? body.source}」`,
          403,
        );
      // E2b：一次完成“看懂 + 抽取”，原图不保存
      const callVision: VisionCall = async (_sc, image, prompt, signal) => {
        const res = await ctx.modelGateway.chatCompletions(
          { householdId: p.householdId, memberId: p.memberId, engineId: 'observe' },
          {
            model: 'hearth-vision' in ctx.models.config.aliases ? 'hearth-vision' : 'hearth-local',
            stream: false,
            messages: [
              {
                role: 'user',
                content: [
                  { type: 'text', text: prompt },
                  { type: 'image_url', image_url: { url: `data:${image.mimeType};base64,${image.data}` } },
                ],
              },
            ],
          },
          { priority: 'batch', signal },
        );
        if (res.status !== 200 || typeof res.body !== 'string')
          throw new HearthError('vision_failed', '图片识别失败', 502);
        return (
          (JSON.parse(res.body) as { choices?: Array<{ message?: { content?: string } }> }).choices?.[0]?.message
            ?.content ?? ''
        ).trim();
      };
      const ex = await extractImage({ vision: callVision, logger: ctx.logger }, scope, {
        data: body.data,
        mimeType: body.mimeType,
      });
      if (!ex || !ex.summary.trim()) return { accepted: 0 };
      const text =
        ex.type === 'other'
          ? ex.summary
          : `${ex.summary}\n要点：${JSON.stringify(ex.fields)}${ex.needsConfirm ? '（待主人核对）' : ''}`;
      const o = ctx.store.observations.add(scope, {
        source: body.source,
        kind: 'image',
        title: '截图',
        body: text,
        dedupeKey: body.dedupeKey,
        occurredAt: body.occurredAt,
      });
      if (o && ex.type !== 'other') {
        const out = ingestLifeEvent({ store: ctx.store, logger: ctx.logger, facts: ctx.facts }, scope, {
          source: 'image',
          sourceId: body.dedupeKey ?? `img:${Date.now()}`,
          title: '图片',
          body: ex.summary,
          fields: { type: ex.type, ...ex.fields },
          extractor: 'vision',
          occurredAt: body.occurredAt,
        });
        if (out.kind === 'created' && ctx.facts)
          factsFromVision(ctx.facts, scope, ex, `image:${body.source}`);
      }
      return { accepted: o ? 1 : 0, text };
    },
  );

  // ---------------- 设备指令 ----------------

  app.get('/api/v1/device/commands', { preHandler: auth }, async (req) => ({
    commands: ctx.store.deviceCommands.claim(scopeOf(req)),
  }));

  app.post(
    '/api/v1/device/commands/:id',
    { preHandler: auth, bodyLimit: 256 * 1024 },
    async (req) => {
      const { id } = idParam.parse(req.params);
      const r = parseBody(commandResult, req.body);
      const scope = scopeOf(req);
      if (!ctx.store.deviceCommands.complete(scope, id, r))
        throw new HearthError('conflict', '指令不存在或已结束', 409);
      // 如果管家已经没在等了（超时），结果以观察的形式回到它面前
      const cmd = ctx.store.deviceCommands.get(id);
      if (cmd && Date.now() - Date.parse(cmd.createdAt) > 15_000) {
        ctx.store.observations.add(scope, {
          source: cmd.capability,
          kind: 'command_result',
          title: `手机执行完成：${cmd.action}`,
          body: `${r.ok ? '成功' : '失败'}：${r.text}`,
          dedupeKey: `cmd:${id}`,
        });
      }
      return { ok: true };
    },
  );

  // ---------------- 计划（docs/BENCHMARK_MUSE.md M1） ----------------

  const planQuery = z.object({
    status: z.enum(['active', 'paused', 'done', 'dropped', 'all']).default('active'),
  });
  app.get('/api/v1/plans', { preHandler: auth }, async (req) => {
    const { status } = planQuery.parse(req.query);
    return { plans: ctx.store.plans.list(scopeOf(req), status) };
  });

  const planPatch = z
    .object({
      complete: z.array(z.number().int().min(0).max(11)).max(12).optional(),
      reopen: z.array(z.number().int().min(0).max(11)).max(12).optional(),
      status: z.enum(['active', 'paused', 'done', 'dropped']).optional(),
    })
    .strict();
  /** 主人在 App 里勾里程碑、暂停 / 放弃计划。 */
  app.patch('/api/v1/plans/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const scope = scopeOf(req);
    const r = ctx.store.plans.update(scope, id, parseBody(planPatch, req.body));
    if (!r) throw new HearthError('not_found', '计划不存在', 404);
    for (const m of r.completed) {
      ctx.store.journal.add(scope, {
        actor: `member:${scope.memberId}`,
        kind: 'goal.progress',
        summary: `${r.plan.title}：完成里程碑「${m.title}」`,
        goalId: r.plan.goalId,
      });
    }
    return r.plan;
  });

  // ---------------- 管家在想什么 ----------------

  app.get('/api/v1/steward', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    return {
      enabled: ctx.steward?.enabled ?? false,
      runs: ctx.store.steward.runs(scope, 20),
      notes: ctx.store.steward.notes(scope, 100),
      wakes: ctx.store.steward.upcomingWakes(scope, 20),
      unseen: ctx.store.observations.unseenCount(scope),
      conversationId: ctx.steward?.workbench(scope) ?? null,
    };
  });

  app.delete('/api/v1/steward/notes/:id', { preHandler: auth }, async (req, reply) => {
    const { id } = idParam.parse(req.params);
    if (!ctx.store.steward.removeNote(scopeOf(req), id))
      throw new HearthError('not_found', '没有这条规矩', 404);
    return reply.status(204).send();
  });

  /** 主人手动让管家现在就看一遍。 */
  app.post('/api/v1/steward/wake', { preHandler: auth }, async (req) => {
    if (!ctx.steward?.enabled)
      throw new HearthError('steward_disabled', '没有开启自主管家（config: steward.enabled）', 409);
    void ctx.steward.run(scopeOf(req), '主人让我现在看看');
    return { ok: true };
  });
}
