/**
 * Hearth 统一错误类型。
 * code：稳定的机器可读错误码（snake_case），供调用方分支判断；
 * status：对应的 HTTP 状态码；message：面向用户的中文说明，不包含敏感信息。
 */
export class HearthError extends Error {
  readonly code: string;
  readonly status: number;

  constructor(code: string, message: string, status = 500, options?: { cause?: unknown }) {
    super(message, options);
    this.name = 'HearthError';
    this.code = code;
    this.status = status;
  }
}

export function isHearthError(err: unknown): err is HearthError {
  return err instanceof HearthError;
}

/** 提取可安全展示的错误信息（不包含堆栈）。 */
export function errorMessage(err: unknown): string {
  if (err instanceof Error) return err.message;
  return String(err);
}
