import type { FastifyInstance } from 'fastify';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { errorMessage, type HearthConfig } from '@hearth/core';
import { createMcpServer, type ToolDef } from '@hearth/mcp-server';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { deviceToolFilter } from './agent.js';

/**
 * 引擎工具白名单（D3：降 token）。配置里给了 `tools` 的外部引擎只通过 /mcp 暴露其中的工具，
 * 其余工具不进入它的提示词；内置 butler 在进程内直接用全量工具，不受此影响。
 * 未配置 `tools`（或非引擎令牌）返回 undefined，表示不过滤。
 */
export function engineToolAllowlist(
  config: HearthConfig,
  engineId: string | null,
): string[] | undefined {
  if (!engineId) return undefined;
  const provider = config.engines.providers[engineId];
  if (!provider || !('tools' in provider)) return undefined;
  return provider.tools;
}

/** 由白名单构造 allow 过滤器；白名单为空或未配置时返回 undefined（全量暴露）。 */
export function toolWhitelistFilter(
  allowlist: string[] | undefined,
): ((tool: ToolDef) => boolean) | undefined {
  if (!allowlist || allowlist.length === 0) return undefined;
  const set = new Set(allowlist);
  return (tool) => set.has(tool.name);
}

/**
 * Hearth MCP Server（Streamable HTTP，无状态模式）。
 * 每个请求用调用者令牌确定身份，新建 Server 与 Transport，请求结束即释放。
 * 引擎配置示例（Hermes）：
 *   mcp_servers:
 *     hearth:
 *       url: http://127.0.0.1:8700/mcp
 *       headers: { Authorization: "Bearer <engine token>" }
 */
export function registerMcpRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'mcp');

  app.post('/mcp', { preHandler: auth }, async (req, reply) => {
    const principal = principalOf(req);
    // 手机上运行的智能体（令牌带 device 作用域）：模型在云端，只能用主人授权范围内的工具
    const onDevice = principal.scopes.includes('device');
    // 设备授权范围过滤（device 令牌）与引擎工具白名单过滤（D3，按 engineId）取交集，互不影响 butler
    const deviceAllow = onDevice ? deviceToolFilter(ctx) : undefined;
    const engineAllow = toolWhitelistFilter(engineToolAllowlist(ctx.config, principal.engineId));
    const allow =
      deviceAllow && engineAllow
        ? (tool: ToolDef) => deviceAllow(tool) && engineAllow(tool)
        : (deviceAllow ?? engineAllow);
    const server = createMcpServer(
      ctx.tools,
      {
        householdId: principal.householdId,
        memberId: principal.memberId,
        engineId: principal.engineId,
        // 缺省按主人发起；外部引擎在调用那一刻，再按正在进行的轮次补全来源与会话
        origin: 'user',
      },
      allow,
      // 手机端智能体（device 作用域）在手机上跑，不在家里的轮次登记里；其余引擎按轮次补全
      onDevice
        ? undefined
        : () => {
            const t = ctx.turns?.resolve(principal.householdId, principal.memberId, principal.engineId ?? null);
            return t ? { origin: t.origin, conversationId: t.conversationId, turnId: t.turnId } : undefined;
          },
    );
    const transport = new StreamableHTTPServerTransport({ sessionIdGenerator: undefined });

    reply.hijack();
    reply.raw.on('close', () => {
      void transport.close();
      void server.close();
    });
    try {
      await server.connect(transport);
      await transport.handleRequest(req.raw, reply.raw, req.body);
    } catch (err) {
      ctx.logger.error({ err: errorMessage(err) }, 'MCP 请求处理失败');
      if (!reply.raw.headersSent) {
        reply.raw.writeHead(500, { 'content-type': 'application/json' });
        reply.raw.end(
          JSON.stringify({
            jsonrpc: '2.0',
            error: { code: -32603, message: '内部错误' },
            id: null,
          }),
        );
      }
    }
  });

  // 无状态模式不支持服务端推送流与会话删除
  const methodNotAllowed = {
    jsonrpc: '2.0',
    error: { code: -32000, message: 'Method not allowed' },
    id: null,
  };
  app.get('/mcp', { preHandler: auth }, async (_req, reply) =>
    reply.status(405).send(methodNotAllowed),
  );
  app.delete('/mcp', { preHandler: auth }, async (_req, reply) =>
    reply.status(405).send(methodNotAllowed),
  );
}
