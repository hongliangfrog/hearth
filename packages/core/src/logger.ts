import pino from 'pino';
import type { Logger } from 'pino';

export type { Logger };

/**
 * 创建结构化日志。
 * 约定：日志中不得出现对话内容、令牌和密钥；redact 作为兜底，防止误打印。
 */
export function createLogger(options: { level?: string; destination?: 1 | 2 } = {}): Logger {
  return pino(
    {
      level: options.level ?? process.env['LOG_LEVEL'] ?? 'info',
      redact: {
        paths: [
          'req.headers.authorization',
          'headers.authorization',
          'authorization',
          'apiKey',
          '*.apiKey',
          'token',
          '*.token',
          'secret',
        ],
        censor: '[redacted]',
      },
    },
    pino.destination(options.destination ?? 1),
  );
}
