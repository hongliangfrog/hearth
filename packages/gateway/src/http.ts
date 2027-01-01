import type { FastifyError, FastifyInstance, FastifyReply, FastifyRequest } from 'fastify';
import { HearthError, errorMessage, isHearthError } from '@hearth/core';
import type { Logger } from '@hearth/core';
import { ZodError } from 'zod';
import type { z } from 'zod';

/** 统一的错误响应格式：{ error: { code, message } }。与 contracts/openapi 一致。 */
export interface ErrorBody {
  error: { code: string; message: string; details?: unknown };
}

export function parseBody<T extends z.ZodTypeAny>(schema: T, value: unknown): z.infer<T> {
  return schema.parse(value ?? {}) as z.infer<T>;
}

export function installErrorHandler(app: FastifyInstance, logger: Logger): void {
  app.setErrorHandler((err: FastifyError | Error, req: FastifyRequest, reply: FastifyReply) => {
    if (err instanceof ZodError) {
      const body: ErrorBody = {
        error: {
          code: 'invalid_request',
          message: '请求参数不正确',
          details: err.issues.map((i) => ({ path: i.path.join('.'), message: i.message })),
        },
      };
      return reply.status(400).send(body);
    }
    if (isHearthError(err)) {
      if (err.status >= 500)
        logger.error({ code: err.code, url: req.url, err: errorMessage(err) }, '请求失败');
      return reply
        .status(err.status)
        .send({ error: { code: err.code, message: err.message } } satisfies ErrorBody);
    }
    const fastifyErr = err as FastifyError;
    if (fastifyErr.statusCode && fastifyErr.statusCode < 500) {
      return reply.status(fastifyErr.statusCode).send({
        error: { code: fastifyErr.code ?? 'bad_request', message: fastifyErr.message },
      } satisfies ErrorBody);
    }
    logger.error({ url: req.url, err: errorMessage(err), stack: err.stack }, '未处理的错误');
    return reply
      .status(500)
      .send({ error: { code: 'internal_error', message: '服务器内部错误' } } satisfies ErrorBody);
  });

  app.setNotFoundHandler((_req, reply) =>
    reply
      .status(404)
      .send({ error: { code: 'not_found', message: '接口不存在' } } satisfies ErrorBody),
  );
}

/**
 * 请求被客户端中断时触发的 AbortSignal。
 * 使用响应的 close 事件：连接关闭且响应尚未写完，即视为客户端取消。
 */
export function clientAbortSignal(reply: FastifyReply): AbortSignal {
  const controller = new AbortController();
  reply.raw.on('close', () => {
    if (!reply.raw.writableFinished)
      controller.abort(new HearthError('aborted', '客户端已断开', 499));
  });
  return controller.signal;
}
