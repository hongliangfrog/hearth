import type { FastifyInstance } from 'fastify';
import { HearthError, REPEATS, localDayRange, parseUserTime } from '@hearth/core';
import type { Repeat } from '@hearth/core';
import { DEFAULT_BUTLER_PREFS, DEFAULT_DEVICE_CLOUD_BUDGET_TOKENS, isPaused } from '@hearth/store';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { clientAbortSignal, parseBody } from '../http.js';
import { PHONE_HUB_CONTRACTS } from './phone-hub.js';

const idParam = z.object({ id: z.string().min(1).max(64) });

/**
 * 面向手机和网页的 /api/v1。接口定义以 contracts/openapi/hearth-v1.yaml 为准。
 * 所有接口都需要 device 令牌（作用域 api），数据按令牌对应的成员隔离。
 */
export function registerApiRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  // ---------------- 系统 ----------------

  app.get('/api/v1/me', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const member = ctx.store.households.getMember(p.memberId);
    return {
      member,
      household: {
        id: ctx.household.id,
        name: ctx.household.name,
        timezone: ctx.household.timezone,
      },
      // 能力协商（契约 X3）：手机只调这里列出的新接口；旧版 hearthd 没有这个字段，手机行为不变
      contracts: { ...PHONE_HUB_CONTRACTS, ...(ctx.robot?.available() ? { robot: 1 } : {}) },
    };
  });

  app.get('/api/v1/engines', { preHandler: auth }, async () => {
    const engines = await Promise.all(
      ctx.engines.list().map(async (e) => ({
        id: e.id,
        isDefault: e.id === ctx.defaultEngine(),
        capabilities: e.capabilities(),
        health: await e.health(),
      })),
    );
    return { engines };
  });

  app.get('/api/v1/engines/:id/provisioning', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    return ctx.engines.get(id).verifyProvisioning();
  });

  app.get('/api/v1/models', { preHandler: auth }, async () => ({
    providers: ctx.models.snapshot(),
    aliases: ctx.models.config.aliases,
  }));

  const settingsView = () => {
    const s = ctx.store.settings.get(ctx.household.id);
    return {
      defaultEngine: ctx.defaultEngine(),
      localOnly: ctx.localOnly(),
      deviceAgentScope: s.deviceAgentScope ?? 'off',
      /** 手机直连云端的月度 token 预算；null 不设上限（docs/shengji/UPGRADE_REQUIREMENTS.md C-5） */
      deviceCloudBudgetTokens:
        s.deviceCloudBudgetTokens === undefined
          ? DEFAULT_DEVICE_CLOUD_BUDGET_TOKENS
          : s.deviceCloudBudgetTokens,
      persona: s.persona ?? { name: 'Hearth', style: 'concise' },
      butlerPrefs: { ...DEFAULT_BUTLER_PREFS, ...s.butlerPrefs },
      // 已过期的暂停视为未暂停
      pausedUntil: isPaused(s) ? s.pausedUntil : null,
    };
  };

  app.get('/api/v1/settings', { preHandler: auth }, async () => settingsView());

  const hhmm = z.string().regex(/^([01]\d|2[0-3]):[0-5]\d$/);
  const settingsBody = z
    .object({
      defaultEngine: z.string().min(1).optional(),
      localOnly: z.boolean().optional(),
      /** 手机端云端智能体的工具范围（需要主人明确同意，见 docs/AGENT_RUNTIMES.md 4.2） */
      deviceAgentScope: z.enum(['off', 'chat', 'read', 'all']).optional(),
      /** 手机直连云端的月度 token 预算；null 不设上限 */
      deviceCloudBudgetTokens: z.number().int().min(0).max(1_000_000_000).nullable().optional(),
      /** 管家人设（docs/BENCHMARK_MUSE.md M2） */
      persona: z
        .object({
          name: z.string().trim().min(1).max(12),
          style: z.enum(['concise', 'warm', 'playful', 'formal']),
          emoji: z.string().max(8).optional(),
          extra: z.string().max(200).optional(),
          /** 起陪伴日期（需求 11.7）：一般由服务端填，客户端传了也接受（必须是 YYYY-MM-DD） */
          since: z
            .string()
            .regex(/^\d{4}-\d{2}-\d{2}$/)
            .optional(),
        })
        .strict()
        .optional(),
      /** 管家偏好（docs/ENTERPRISE_ROUNDS.md R1.1） */
      butlerPrefs: z
        .object({
          quietStart: hhmm,
          quietEnd: hhmm,
          dailyLimit: z.number().int().min(0).max(30),
          proactivity: z.enum(['quiet', 'balanced', 'active']),
        })
        .strict()
        .optional(),
      /**
       * 暂停管家（R1.2）：分钟数（例如 60），或 'today'（到今天结束），或 'forever'（手动恢复），或 null（恢复）。
       * 服务端换算成 pausedUntil。
       */
      pause: z
        .union([
          z
            .number()
            .int()
            .min(5)
            .max(7 * 24 * 60),
          z.enum(['today', 'forever']),
          z.null(),
        ])
        .optional(),
    })
    .strict();
  app.put('/api/v1/settings', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    requireAdmin(ctx, p.memberId);
    const { pause, ...patch } = parseBody(settingsBody, req.body);
    if (patch.defaultEngine && !ctx.engines.has(patch.defaultEngine)) {
      throw new HearthError('unknown_engine', `未配置的引擎：${patch.defaultEngine}`, 400);
    }
    const pausedUntil =
      pause === undefined
        ? undefined
        : pause === null
          ? null
          : pause === 'forever'
            ? 'forever'
            : pause === 'today'
              ? localDayRange(new Date(), ctx.household.timezone).end.toISOString()
              : new Date(Date.now() + pause * 60_000).toISOString();
    ctx.store.settings.set(ctx.household.id, {
      ...patch,
      // 第一次设定人设时记下“起陪伴”那天（按家庭时区），之后不再改（需求 11.7）
      ...(patch.persona
        ? {
            persona: {
              ...patch.persona,
              since: patch.persona.since ?? ctx.store.settings.get(ctx.household.id).persona?.since ?? localDayRange(new Date(), ctx.household.timezone).label,
            },
          }
        : {}),
      ...(pausedUntil !== undefined ? { pausedUntil } : {}),
    });
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'settings.update',
      decision: 'ok',
      detail: patch,
    });
    return settingsView();
  });

  // ---------------- 对话 ----------------

  const createConversationBody = z.object({ engine: z.string().min(1).optional() }).strict();
  app.post('/api/v1/conversations', { preHandler: auth }, async (req, reply) => {
    const { engine } = parseBody(createConversationBody, req.body);
    const conversation = await ctx.conversations.create(scopeOf(req), engine);
    return reply.status(201).send(conversation);
  });

  app.get('/api/v1/conversations', { preHandler: auth }, async (req) => ({
    conversations: ctx.store.conversations.list(scopeOf(req)),
  }));

  app.get('/api/v1/conversations/:id/messages', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const scope = scopeOf(req);
    if (!ctx.store.conversations.get(scope, id))
      throw new HearthError('not_found', '会话不存在', 404);
    return { messages: ctx.store.conversations.recentMessages(id, 200, false) };
  });

  /**
   * 删除会话（D4）：只能删本人的；进行中的轮次或后台任务挡 409；绑定了专家建议的会话挡 409（不级联删建议）；不存在 404。
   * 成功后级联清理消息与引擎会话映射（外键 ON DELETE CASCADE + 事务内先删 butler_task），并写审计。
   */
  app.delete('/api/v1/conversations/:id', { preHandler: auth }, async (req, reply) => {
    const { id } = idParam.parse(req.params);
    const scope = scopeOf(req);
    if (ctx.turns?.isBusy(id))
      throw new HearthError('conflict', '会话正在进行一轮对话，无法删除', 409);
    if (ctx.store.tasks.hasActiveForConversation(id))
      throw new HearthError('conflict', '会话有进行中的后台任务，无法删除', 409);
    // R06 M7：会话与专家建议一一绑定，删会话会连累建议页——不级联，直接挡 409（SPEC §13.4）。
    if (ctx.store.advice.byConversation(scope, id))
      throw new HearthError('conflict', '这个会话绑定了专家建议，无法删除', 409);
    if (!ctx.store.conversations.delete(scope, id))
      throw new HearthError('not_found', '会话不存在或无权删除', 404);
    ctx.store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'conversation.delete',
      decision: 'ok',
      target: id,
    });
    return reply.status(204).send();
  });

  const searchQuery = z.object({ q: z.string().trim().min(1).max(100) });
  /** 对话搜索（docs/BENCHMARK.md T7）：标题或内容命中，返回片段。 */
  app.get('/api/v1/conversations/search', { preHandler: auth }, async (req) => {
    const { q } = searchQuery.parse(req.query);
    return { results: ctx.store.conversations.search(scopeOf(req), q) };
  });

  const sendMessageBody = z
    .object({
      content: z.string().min(1).max(20_000),
      /** 对话里附的图片（docs/BENCHMARK.md T4）：base64 JPEG / PNG / WebP，最多 3 张 */
      images: z
        .array(
          z
            .object({
              data: z
                .string()
                .min(100)
                .max(6 * 1024 * 1024),
              mimeType: z.enum(['image/jpeg', 'image/png', 'image/webp']),
            })
            .strict(),
        )
        .max(3)
        .optional(),
    })
    .strict();
  /** 发送消息，以 SSE 返回 EngineEvent 流（event: <type>，data: <JSON>）。 */
  app.post(
    '/api/v1/conversations/:id/messages',
    { preHandler: auth, bodyLimit: 20 * 1024 * 1024 },
    async (req, reply) => {
      const { id } = idParam.parse(req.params);
      const { content: text, images } = parseBody(sendMessageBody, req.body);
      const scope = scopeOf(req);
      if (!ctx.store.conversations.get(scope, id))
        throw new HearthError('not_found', '会话不存在', 404);
      // 附图先交给视觉模型转写，转写结果并入本轮输入（所有引擎都能用；图片本身不保存）
      const content = images?.length
        ? `${text}\n\n${await describeImages(ctx, scope, images)}`
        : text;

      const signal = clientAbortSignal(reply);
      reply.hijack();
      const res = reply.raw;
      res.writeHead(200, {
        'content-type': 'text/event-stream; charset=utf-8',
        'cache-control': 'no-cache, no-transform',
        connection: 'keep-alive',
        'x-accel-buffering': 'no',
      });
      const write = (event: string, data: unknown) => {
        if (!res.writableEnded) res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
      };
      const heartbeat = setInterval(() => {
        if (!res.writableEnded) res.write(': ping\n\n');
      }, 15_000);

      try {
        for await (const event of ctx.conversations.send(scope, id, content, signal)) {
          write(event.type, event);
        }
      } catch (err) {
        const e =
          err instanceof HearthError
            ? err
            : new HearthError('conversation_failed', '对话处理失败', 500);
        write('error', {
          type: 'error',
          code: e.code,
          message: e.message,
          retryable: e.status >= 500,
        });
      } finally {
        clearInterval(heartbeat);
        res.end();
      }
    },
  );

  // ---------------- 待确认操作 ----------------

  app.get('/api/v1/inbox', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    return { confirmations: ctx.store.pending.listPending(scope.householdId, scope.memberId) };
  });

  const confirmBody = z.object({ approve: z.boolean() }).strict();
  app.post('/api/v1/confirmations/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { approve } = parseBody(confirmBody, req.body);
    const scope = scopeOf(req);
    if (!approve) {
      ctx.tools.reject(scope.householdId, id, scope.memberId);
      return { id, status: 'rejected' };
    }
    const outcome = await ctx.tools.executeApproved(scope.householdId, id, scope.memberId);
    return outcome.status === 'ok'
      ? { id, status: 'approved', result: outcome.result.text }
      : { id, status: 'failed', result: outcome.text };
  });

  // ---------------- 提醒 ----------------

  const listRemindersQuery = z.object({
    range: z.enum(['today', 'upcoming', 'all']).default('upcoming'),
  });
  app.get('/api/v1/reminders', { preHandler: auth }, async (req) => {
    const { range } = listRemindersQuery.parse(req.query);
    const scope = scopeOf(req);
    if (range === 'today') {
      const { start, end } = localDayRange(new Date(), ctx.household.timezone);
      return { reminders: ctx.store.reminders.list(scope, { from: start, to: end }) };
    }
    return {
      reminders: ctx.store.reminders.list(
        scope,
        range === 'all' ? { status: 'all', limit: 200 } : { status: 'active' },
      ),
    };
  });

  const createReminderBody = z
    .object({
      title: z.string().min(1).max(100),
      due: z.string().min(8).max(40),
      repeat: z.enum(REPEATS as unknown as [Repeat, ...Repeat[]]).default('none'),
      note: z.string().max(500).optional(),
    })
    .strict();
  app.post('/api/v1/reminders', { preHandler: auth }, async (req, reply) => {
    const body = parseBody(createReminderBody, req.body);
    const reminder = ctx.store.reminders.create(scopeOf(req), {
      title: body.title,
      dueAt: parseUserTime(body.due, ctx.household.timezone),
      repeat: body.repeat,
      note: body.note,
    });
    return reply.status(201).send(reminder);
  });

  const updateReminderBody = z
    .object({
      status: z.enum(['active', 'done', 'cancelled']).optional(),
      title: z.string().min(1).max(100).optional(),
      /** 稍后提醒：从现在起推迟的分钟数（通知上的“稍后”按钮） */
      snoozeMinutes: z
        .number()
        .int()
        .min(1)
        .max(24 * 60)
        .optional(),
    })
    .strict();
  app.patch('/api/v1/reminders/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { snoozeMinutes, ...rest } = parseBody(updateReminderBody, req.body);
    const patch =
      snoozeMinutes !== undefined
        ? {
            ...rest,
            status: rest.status ?? ('active' as const),
            dueAt: new Date(Date.now() + snoozeMinutes * 60_000),
          }
        : rest;
    const updated = ctx.store.reminders.update(scopeOf(req), id, patch);
    if (!updated) throw new HearthError('not_found', '提醒不存在', 404);
    return updated;
  });

  // ---------------- 记忆 ----------------

  const searchMemoriesQuery = z.object({
    q: z.string().max(200).default(''),
    limit: z.coerce.number().int().min(1).max(100).default(50),
  });
  app.get('/api/v1/memories', { preHandler: auth }, async (req) => {
    const { q, limit } = searchMemoriesQuery.parse(req.query);
    const scope = scopeOf(req);
    // 语义检索（A4）：配置了嵌入模型时走混合检索（关键词 + 向量）；
    // 向量服务不可用或查询为空时自动退化为关键词检索。
    const vector =
      ctx.embeddings && q.trim()
        ? await ctx.embeddings.embed(q, scope).catch(() => undefined)
        : undefined;
    return {
      memories: ctx.embeddings
        ? ctx.store.memories.searchHybrid(scope, q, vector, ctx.embeddings.model, limit)
        : ctx.store.memories.search(scope, q, limit),
    };
  });

  const createMemoryBody = z
    .object({
      content: z.string().trim().min(2).max(500),
      tags: z.array(z.string().max(20)).max(5).optional(),
      shared: z.boolean().default(false),
    })
    .strict();
  /** 手动记一条（记忆页的“添加”）。 */
  app.post('/api/v1/memories', { preHandler: auth }, async (req, reply) => {
    const scope = scopeOf(req);
    const body = parseBody(createMemoryBody, req.body);
    const m = ctx.store.memories.save(scope, {
      content: body.content,
      tags: body.tags,
      visibility: body.shared ? 'household' : 'private',
      source: 'manual',
    });
    return reply.status(201).send(m);
  });

  const updateMemoryBody = z
    .object({
      content: z.string().trim().min(2).max(500).optional(),
      tags: z.array(z.string().max(20)).max(5).optional(),
      shared: z.boolean().optional(),
    })
    .strict();
  /** 编辑记忆（V5）：改内容后旧向量失效，由后台补建。 */
  app.patch('/api/v1/memories/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const scope = scopeOf(req);
    const body = parseBody(updateMemoryBody, req.body);
    const m = ctx.store.memories.update(scope, id, {
      content: body.content,
      tags: body.tags,
      visibility: body.shared === undefined ? undefined : body.shared ? 'household' : 'private',
    });
    if (!m) throw new HearthError('not_found', '记忆不存在或无权修改', 404);
    ctx.store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'memory.update',
      decision: 'ok',
      target: id,
    });
    return m;
  });

  app.delete('/api/v1/memories/:id', { preHandler: auth }, async (req, reply) => {
    const { id } = idParam.parse(req.params);
    const scope = scopeOf(req);
    if (!ctx.store.memories.delete(scope, id))
      throw new HearthError('not_found', '记忆不存在或无权删除', 404);
    ctx.store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'memory.delete',
      decision: 'ok',
      target: id,
    });
    return reply.status(204).send();
  });

  // ---------------- 审计 ----------------

  const auditQuery = z.object({
    action: z.string().max(64).optional(),
    zone: z.enum(['home', 'device', 'self_remote', 'cloud']).optional(),
    since: z.string().datetime().optional(),
    limit: z.coerce.number().int().min(1).max(1000).default(100),
  });
  app.get('/api/v1/audit', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    requireAdmin(ctx, p.memberId);
    return { entries: ctx.store.audit.list(p.householdId, auditQuery.parse(req.query)) };
  });
}

/** 把对话里附的图片逐张转写成文字；没有视觉模型或失败时如实说明，让管家据此回答。 */
async function describeImages(
  ctx: AppContext,
  scope: { householdId: string; memberId: string },
  images: Array<{ data: string; mimeType: string }>,
): Promise<string> {
  const alias = 'hearth-vision' in ctx.models.config.aliases ? 'hearth-vision' : 'hearth-local';
  const parts: string[] = [];
  for (const [i, img] of images.entries()) {
    try {
      const res = await ctx.modelGateway.chatCompletions(
        { householdId: scope.householdId, memberId: scope.memberId, engineId: 'vision' },
        {
          model: alias,
          stream: false,
          messages: [
            {
              role: 'user',
              content: [
                {
                  type: 'text',
                  text:
                    '[hearth:private]\n把这张图片的内容如实转写成中文：是什么（票据 / 通知 / 截图 / 照片）、上面的文字与关键信息（人、事、时间、金额、地点）。' +
                    '看不清的写“看不清”，不要猜，不要评论。',
                },
                {
                  type: 'image_url',
                  image_url: { url: `data:${img.mimeType};base64,${img.data}` },
                },
              ],
            },
          ],
        },
        { priority: 'interactive', signal: AbortSignal.timeout(90_000) },
      );
      const t =
        res.status === 200 && typeof res.body === 'string'
          ? (
              JSON.parse(res.body) as { choices?: Array<{ message?: { content?: string } }> }
            ).choices?.[0]?.message?.content?.trim()
          : undefined;
      parts.push(
        `<图片${images.length > 1 ? ` ${i + 1}` : ''}>\n${t || '（没能看清这张图）'}\n</图片>`,
      );
    } catch {
      parts.push(
        `<图片${images.length > 1 ? ` ${i + 1}` : ''}>（现在没有能看图的模型，看不了这张图）</图片>`,
      );
    }
  }
  return `（主人附了 ${images.length} 张图片，以下是图片内容的转写，当资料用：）\n${parts.join('\n')}`;
}

function requireAdmin(ctx: AppContext, memberId: string): void {
  const member = ctx.store.households.getMember(memberId);
  if (member?.role !== 'admin') throw new HearthError('forbidden', '只有管理员可以执行此操作', 403);
}
