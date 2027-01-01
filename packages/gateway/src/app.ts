import { hearthVersion } from '@hearth/core';
import Fastify from 'fastify';
import type { FastifyBaseLogger, FastifyInstance } from 'fastify';
import type { AppContext } from './context.js';
import { installErrorHandler } from './http.js';
import { registerAgentRoutes } from './routes/agent.js';
import { registerApiRoutes } from './routes/api.js';
import { registerButlerRoutes } from './routes/butler.js';
import { registerAccessRoutes } from './routes/access.js';
import { registerAccountRoutes } from './routes/account.js';
import { registerEverydayRoutes } from './routes/everyday.js';
import { registerLlmRoutes } from './routes/llm.js';
import { registerMcpRoutes } from './routes/mcp.js';
import { registerTaskRoutes } from './routes/tasks.js';
import { registerStreamRoutes } from './routes/stream.js';
import { registerFeedbackRoutes } from './routes/feedback.js';
import { registerSyncRoutes } from './routes/sync.js';
import { registerReplicationRoutes } from './routes/replication.js';
import { registerPhoneHubRoutes } from './routes/phone-hub.js';
import { registerRobotRoutes } from './routes/robot.js';
import { registerReminderMirrorRoutes } from './routes/reminders-mirror.js';
import { registerDiagnosticsRoutes } from './routes/diagnostics.js';
import { mindRoutes } from './routes/mind.js';
import { registerCardRoutes } from './routes/cards.js';
import { registerAdviceRoutes } from './routes/advice.js';
import { registerEvolutionRoutes } from './routes/evolution.js';

/**
 * 组装 HTTP 服务。三组接口共用一个端口，按令牌作用域隔离：
 *   /api/v1/*   手机与网页（device 令牌，作用域 api）
 *   /mcp        引擎调用家庭工具（engine 令牌，作用域 mcp）
 *   /llm/v1/*   引擎调用模型网关（engine 令牌，作用域 llm）
 */
export function buildApp(ctx: AppContext): FastifyInstance {
  const app: FastifyInstance = Fastify({
    // 使用 Hearth 自己的 pino 实例；请求日志不记录请求体（可能包含对话内容）
    loggerInstance: ctx.logger as FastifyBaseLogger,
    bodyLimit: 1024 * 1024,
    // 只信任本机反向代理（Caddy）传来的客户端地址
    trustProxy: '127.0.0.1',
  });

  installErrorHandler(app, ctx.logger);

  // 健康检查不需要鉴权。家里主机只回 {ok:true}，不泄露版本与进程号（它可能被反代暴露出去）。
  // 手机上的 Phone_Core 只听回环（config/profiles/phone.yaml 的 server.host=127.0.0.1），
  // 所以额外回几个字段，让 App 的状态页能显示 pid / 跑了多久 / 版本
  //（字段名与 scripts/phone/hearth-phone status 一字不差，解析端在 TermuxLogic.kt 的 HealthProbe）。
  app.get('/healthz', async () => {
    if (ctx.config.runtime.kind !== 'phone') return { ok: true };
    return {
      ok: true,
      running: true,
      pid: process.pid,
      uptimeSec: Math.floor(process.uptime()),
      port: ctx.config.server.port,
      version: hearthVersion(),
    };
  });

  registerApiRoutes(app, ctx);
  registerButlerRoutes(app, ctx);
  registerEverydayRoutes(app, ctx);
  registerAccessRoutes(app, ctx);
  registerAccountRoutes(app, ctx);
  registerAgentRoutes(app, ctx);
  registerTaskRoutes(app, ctx);
  registerStreamRoutes(app, ctx);
  registerFeedbackRoutes(app, ctx);
  registerSyncRoutes(app, ctx);
  registerReplicationRoutes(app, ctx);
  registerPhoneHubRoutes(app, ctx);
  registerRobotRoutes(app, ctx);
  registerReminderMirrorRoutes(app, ctx);
  registerDiagnosticsRoutes(app, ctx);
  mindRoutes(app, ctx);
  registerCardRoutes(app, ctx);
  registerAdviceRoutes(app, ctx);
  registerEvolutionRoutes(app, ctx);
  registerMcpRoutes(app, ctx);
  registerLlmRoutes(app, ctx);
  return app;
}
