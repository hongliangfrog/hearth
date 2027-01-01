import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import type { ToolDef } from '@hearth/mcp-server';
import type { DeviceAgentScope } from '@hearth/store';
import { z } from 'zod';
import { zodToJsonSchema } from 'zod-to-json-schema';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/**
 * 智能体接口（docs/AGENT_RUNTIMES.md）：不在家里运行的智能体使用家庭工具与情境的通道。
 *
 * - `GET  /api/v1/agent/context`        情境快照（DeepSeek Harness 的 dsh-hearth 插件、手机端智能体每轮取用）
 * - `GET  /api/v1/agent/tools`          工具清单（OpenAI function 格式），按主人同意的范围下发
 * - `POST /api/v1/agent/tools/:name`    执行工具：与 MCP 同一条执行管线（授权 → 执行 / 待确认 / 拒绝 → 审计）
 * - `POST /api/v1/conversations/:id/turns`  记录一轮在手机上完成的对话，保证换设备、换引擎都能看到
 *
 * 手机端智能体的模型在云端，工具返回的家庭数据会发给云端模型，因此工具范围必须经过主人同意（deviceAgentScope）。
 */

/** 手机端智能体在对话列表中显示的引擎 ID（不经过引擎注册表）。 */
export const DEVICE_ENGINE_ID = 'device';

/** 手机上运行的 DeepSeek Harness（经 Termux）使用的引擎 ID。 */
export const PHONE_DSH_ENGINE_ID = 'phone-dsh';

const toolName = z.object({ name: z.string().regex(/^[a-z][a-z0-9_]{1,63}$/) });

export function registerAgentRoutes(app: FastifyInstance, ctx: AppContext): void {
  const apiAuth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };
  const deviceScope = (): DeviceAgentScope =>
    ctx.store.settings.get(ctx.household.id).deviceAgentScope ?? 'off';

  /** 某个范围下可用的工具。 */
  const toolsFor = (
    _scope: DeviceAgentScope,
    caller?: { householdId: string; memberId: string },
  ): readonly ToolDef[] =>
    (caller ? ctx.tools.toolsFor(caller) : ctx.tools.tools).filter(deviceToolFilter(ctx));

  // ---------------- 情境快照 ----------------

  const contextQuery = z.object({ q: z.string().max(500).default('') });
  const contextHandler = async (req: Parameters<typeof principalOf>[0]) => {
    const { q } = contextQuery.parse(req.query);
    const scope = scopeOf(req);
    // text：旧字段，保持原样；structured：三段 + 预算 + 引用（插件每步推理前按段注入，外部内容带「资料」标签）
    return {
      text: ctx.conversations.contextFor(scope, q) ?? '',
      structured: ctx.conversations.structuredContextFor(scope, q) ?? null,
    };
  };
  // 引擎令牌（mcp 作用域）与设备令牌（api 作用域）都可以取；两者都只拿到令牌所属成员的数据
  app.get('/api/v1/agent/context', { preHandler: anyScope(ctx, ['mcp', 'api']) }, contextHandler);

  // ---------------- 工具 ----------------

  app.get('/api/v1/agent/tools', { preHandler: apiAuth }, async (req) => {
    const scope = deviceScope();
    return {
      scope,
      tools: toolsFor(scope, scopeOf(req)).map((t) => ({
        type: 'function',
        function: {
          name: t.name,
          description: t.description,
          parameters: toJsonSchema(t),
        },
        risk: t.risk,
      })),
    };
  });

  app.post(
    '/api/v1/agent/tools/:name',
    { preHandler: apiAuth, bodyLimit: 256 * 1024 },
    async (req, reply) => {
      const p = principalOf(req);
      const { name } = toolName.parse(req.params);
      const scope = deviceScope();
      const allowed = toolsFor(scope, { householdId: p.householdId, memberId: p.memberId }).some(
        (t) => t.name === name,
      );
      if (!allowed) {
        ctx.store.audit.write({
          householdId: p.householdId,
          memberId: p.memberId,
          actor: `device:${p.tokenId}`,
          action: `tool.${name}`,
          decision: 'deny',
          detail: { rule: 'device_agent_scope', scope },
        });
        throw new HearthError(
          'forbidden',
          scope === 'off' || scope === 'chat'
            ? '手机端智能体没有获得使用家庭工具的授权'
            : '这个工具不在手机端智能体的授权范围内（当前只允许只读工具）',
          403,
        );
      }
      const outcome = await ctx.tools.execute(name, req.body ?? {}, {
        householdId: p.householdId,
        memberId: p.memberId,
        engineId: DEVICE_ENGINE_ID,
        origin: 'user',
      });
      // 与 MCP 返回给模型的文本保持一致，客户端直接作为工具结果交给模型
      switch (outcome.status) {
        case 'ok':
          return { status: 'ok', text: outcome.result.text };
        case 'pending_confirmation':
          return {
            status: 'pending_confirmation',
            text: outcome.text,
            pendingId: outcome.pending.id,
          };
        case 'denied':
        case 'handoff':
          return reply.status(200).send({ status: outcome.status, text: outcome.text });
        case 'error':
          return reply
            .status(200)
            .send({ status: 'error', text: outcome.text, code: outcome.code });
      }
    },
  );

  // ---------------- 手机端完成的一轮对话 ----------------

  const turnBody = z
    .object({
      input: z.string().min(1).max(20_000),
      output: z.string().max(100_000),
      status: z.enum(['complete', 'error', 'cancelled']).default('complete'),
      /** 使用的模型（写入审计，出网记录可见） */
      model: z.string().max(100).optional(),
      provider: z.string().max(100).optional(),
    })
    .strict();
  const idParam = z.object({ id: z.string().min(1).max(64) });

  /**
   * 为手机上运行的 DeepSeek Harness 签发 MCP 令牌（作用域 mcp + device，不含 llm：它的模型在云端，
   * 不使用家里的模型网关）。每台设备一个，重复调用时吊销旧令牌。令牌只返回这一次。
   */
  app.post('/api/v1/agent/engine-token', { preHandler: apiAuth }, async (req, reply) => {
    const p = principalOf(req);
    const label = `phone-dsh:${p.tokenId}`;
    for (const t of ctx.store.tokens.list(p.householdId)) {
      if (t.label === label && !t.revokedAt) ctx.store.tokens.revoke(t.id);
    }
    const { id, token } = ctx.store.tokens.issue({
      kind: 'engine',
      householdId: p.householdId,
      memberId: p.memberId,
      engineId: PHONE_DSH_ENGINE_ID,
      label,
      scopes: ['mcp', 'device'],
    });
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `device:${p.tokenId}`,
      action: 'token.issue_phone_engine',
      decision: 'ok',
      target: id,
    });
    return reply.status(201).send({ id, token, mcpPath: '/mcp', scope: deviceScope() });
  });

  /** 新建一个手机端智能体的会话（引擎为 device）。 */
  app.post('/api/v1/agent/conversations', { preHandler: apiAuth }, async (req, reply) => {
    const c = ctx.store.conversations.create(scopeOf(req), DEVICE_ENGINE_ID);
    return reply.status(201).send(c);
  });

  app.post(
    '/api/v1/conversations/:id/turns',
    { preHandler: apiAuth, bodyLimit: 512 * 1024 },
    async (req, reply) => {
      const p = principalOf(req);
      const { id } = idParam.parse(req.params);
      const scope = scopeOf(req);
      const conversation = ctx.store.conversations.get(scope, id);
      if (!conversation) throw new HearthError('not_found', '会话不存在', 404);
      const body = parseBody(turnBody, req.body);
      ctx.store.conversations.appendMessage(id, 'user', body.input);
      const message = ctx.store.conversations.appendMessage(
        id,
        'assistant',
        body.output,
        body.status,
      );
      // 手机上完成的一轮也提炼候选记忆（与家里的对话一致）
      if (body.status === 'complete') {
        ctx.conversations.afterExternalTurn(scope, body.input, conversation.engineId);
      }
      ctx.store.audit.write({
        householdId: p.householdId,
        memberId: p.memberId,
        actor: `device:${p.tokenId}`,
        action: 'llm.device_agent',
        decision: body.status === 'complete' ? 'ok' : body.status,
        target: id,
        zone: 'cloud',
        provider: body.provider,
        model: body.model,
      });
      return reply.status(201).send(message);
    },
  );
}

/**
 * 手机端智能体（云端模型）可用的工具：由主人同意的 deviceAgentScope 决定。
 * 供 /api/v1/agent/tools 与 MCP（手机上运行的 DeepSeek Harness）共用。
 */
/**
 * 手机端智能体（云端模型）可用的工具：由主人同意的 deviceAgentScope 决定。
 * 供 /api/v1/agent/tools 与 MCP（手机上运行的 DeepSeek Harness）共用。
 *
 * 收紧规则（docs/shengji/UPGRADE_REQUIREMENTS.md C-4）：即使主人给了 all，
 * **影响家庭之外**的操作类工具（external 且非只读，例如发消息、对外付款准备）也不下发给
 * 直连会话——直连兜底只做家里系统内的事，对外动作留给家里网关模式（有完整审计与守门员）。
 */
export function deviceAgentAllows(
  scope: DeviceAgentScope,
  tool: Pick<ToolDef, 'risk' | 'external'>,
): boolean {
  switch (scope) {
    case 'off':
    case 'chat':
      return false;
    case 'read':
      return tool.risk === 'read';
    case 'all':
      return !(tool.external && tool.risk !== 'read');
  }
}

export function deviceToolFilter(ctx: AppContext): (tool: ToolDef) => boolean {
  const scope: DeviceAgentScope =
    ctx.store.settings.get(ctx.household.id).deviceAgentScope ?? 'off';
  return (tool) => deviceAgentAllows(scope, tool);
}

/** 任一作用域通过即可。 */
function anyScope(ctx: AppContext, scopes: Array<'api' | 'mcp'>) {
  const checks = scopes.map((s) => requireScope(ctx.store, s));
  return async (
    req: Parameters<ReturnType<typeof requireScope>>[0],
    reply: Parameters<ReturnType<typeof requireScope>>[1],
  ) => {
    let last: unknown;
    for (const check of checks) {
      try {
        await check(req, reply);
        return;
      } catch (err) {
        last = err;
      }
    }
    throw last;
  };
}

/** zod 原始形状 → JSON Schema（OpenAI function parameters）。 */
export function toJsonSchema(tool: ToolDef): Record<string, unknown> {
  const schema = zodToJsonSchema(z.object(tool.input).strict(), {
    $refStrategy: 'none',
    target: 'openApi3',
  }) as Record<string, unknown>;
  delete schema['$schema'];
  return schema;
}
