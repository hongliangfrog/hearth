import { Readable } from 'node:stream';
import type { ReadableStream as NodeWebReadableStream } from 'node:stream/web';
import type { FastifyInstance } from 'fastify';
import { isPriority } from '@hearth/core';
import type { Priority } from '@hearth/core';
import type { ChatRequestBody } from '@hearth/model-gateway';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { clientAbortSignal, parseBody } from '../http.js';

const chatBodySchema = z
  .object({
    model: z.string().optional(),
    messages: z.array(z.object({ role: z.string() }).passthrough()).min(1),
    stream: z.boolean().optional(),
    tools: z.array(z.unknown()).optional(),
  })
  .passthrough();

/**
 * 模型网关的 OpenAI 兼容接口。所有引擎的模型提供方都指向这里：
 *   base_url = http://127.0.0.1:8700/llm/v1，api_key = <engine token>，model = hearth-auto
 *
 * 可选请求头 X-Hearth-Priority：interactive（默认）/ deadline / batch，用于推理调度。
 */
export function registerLlmRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'llm');

  app.get('/llm/v1/models', { preHandler: auth }, async () => ctx.modelGateway.listModels());

  app.post(
    '/llm/v1/chat/completions',
    { preHandler: auth, bodyLimit: 20 * 1024 * 1024 },
    async (req, reply) => {
      const principal = principalOf(req);
      const body = parseBody(chatBodySchema, req.body);
      const header = req.headers['x-hearth-priority'];
      const priority: Priority = isPriority(header) ? header : 'interactive';
      const signal = clientAbortSignal(reply);

      const result = await ctx.modelGateway.chatCompletions(
        {
          householdId: principal.householdId,
          memberId: principal.memberId,
          engineId: principal.engineId,
        },
        body as ChatRequestBody,
        { priority, signal },
      );

      reply.status(result.status).headers(result.headers);
      if (typeof result.body === 'string') return reply.send(result.body);
      return reply.send(Readable.fromWeb(result.body as NodeWebReadableStream<Uint8Array>));
    },
  );
}
