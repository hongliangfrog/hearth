import type { Readable, Writable } from 'node:stream';

/**
 * 以换行分隔的 JSON-RPC 2.0 传输（与 DeepSeek Harness 的 dsh-sdk-protocol 相同的线格式）：
 * 每行一个 JSON 帧；带 id 且有 result/error 的是响应，只有 method 的是通知。
 * 只实现客户端需要的部分：发请求、收响应、收通知。
 */

export class JsonRpcError extends Error {
  constructor(
    readonly code: number,
    message: string,
    readonly data?: unknown,
  ) {
    super(message);
    this.name = 'JsonRpcError';
  }
}

export class TransportClosed extends Error {
  constructor(message = 'JSON-RPC 连接已关闭') {
    super(message);
    this.name = 'TransportClosed';
  }
}

interface Pending {
  resolve: (v: unknown) => void;
  reject: (e: Error) => void;
  timer: NodeJS.Timeout | undefined;
}

export type NotificationHandler = (method: string, params: unknown) => void;

/** 连接关闭时的回调（子进程挂了、stdout 结束）。 */
export type CloseHandler = (err: Error) => void;

export class JsonRpcLineClient {
  private nextId = 1;
  private buffer = '';
  private readonly pending = new Map<number, Pending>();
  private readonly handlers = new Set<NotificationHandler>();
  private readonly closeHandlers = new Set<CloseHandler>();
  private closed = false;
  private closeReason: Error | undefined;

  constructor(
    input: Readable,
    private readonly output: Writable,
  ) {
    input.setEncoding('utf8');
    input.on('data', (chunk: string) => this.onData(chunk));
    input.on('end', () => this.close(new TransportClosed()));
    input.on('error', (err: Error) => this.close(err));
  }

  get isClosed(): boolean {
    return this.closed;
  }

  onNotification(handler: NotificationHandler): () => void {
    this.handlers.add(handler);
    return () => this.handlers.delete(handler);
  }

  /**
   * 监听连接关闭。已经在等的轮次靠这个回调立即结束，
   * 否则子进程崩了只能干等到超时（需求 2.4：崩溃后下一轮要马上能重试）。
   */
  onClose(handler: CloseHandler): () => void {
    if (this.closed) handler(this.closeReason ?? new TransportClosed());
    this.closeHandlers.add(handler);
    return () => this.closeHandlers.delete(handler);
  }

  request<T>(method: string, params?: unknown, timeoutMs?: number): Promise<T> {
    if (this.closed) return Promise.reject(new TransportClosed());
    const id = this.nextId++;
    const frame = JSON.stringify(
      params === undefined
        ? { jsonrpc: '2.0', id, method }
        : { jsonrpc: '2.0', id, method, params },
    );
    return new Promise<T>((resolve, reject) => {
      const timer = timeoutMs
        ? setTimeout(() => {
            this.pending.delete(id);
            reject(new Error(`JSON-RPC 请求超时：${method}（${timeoutMs}ms）`));
          }, timeoutMs)
        : undefined;
      this.pending.set(id, { resolve: (v) => resolve(v as T), reject, timer });
      this.output.write(`${frame}\n`, (err) => {
        if (err) {
          this.pending.delete(id);
          if (timer) clearTimeout(timer);
          reject(err);
        }
      });
    });
  }

  /** 关闭：让所有未完成的请求失败，并通知在等事件的轮次。不负责结束底层进程。 */
  close(reason: Error = new TransportClosed()): void {
    if (this.closed) return;
    this.closed = true;
    this.closeReason = reason;
    for (const [, p] of this.pending) {
      if (p.timer) clearTimeout(p.timer);
      p.reject(reason);
    }
    this.pending.clear();
    for (const h of [...this.closeHandlers]) {
      try {
        h(reason);
      } catch {
        // 关闭回调不得影响其它回调
      }
    }
  }

  private onData(chunk: string): void {
    this.buffer += chunk;
    let nl: number;
    while ((nl = this.buffer.indexOf('\n')) >= 0) {
      const line = this.buffer.slice(0, nl).trim();
      this.buffer = this.buffer.slice(nl + 1);
      if (line) this.onFrame(line);
    }
  }

  private onFrame(line: string): void {
    let frame: {
      id?: number | string;
      method?: string;
      params?: unknown;
      result?: unknown;
      error?: { code: number; message: string; data?: unknown };
    };
    try {
      frame = JSON.parse(line) as typeof frame;
    } catch {
      return; // 非 JSON 行忽略（协议要求 stdout 只有帧，这里只是防御）
    }
    if (frame.method && frame.id === undefined) {
      for (const h of this.handlers) h(frame.method, frame.params);
      return;
    }
    if (frame.method && frame.id !== undefined) {
      // 服务端发起的请求：当前协议不会发生；回复“方法不存在”，避免对端等待
      this.output.write(
        `${JSON.stringify({ jsonrpc: '2.0', id: frame.id, error: { code: -32601, message: 'Method not found' } })}\n`,
      );
      return;
    }
    const id = typeof frame.id === 'number' ? frame.id : Number(frame.id);
    const p = this.pending.get(id);
    if (!p) return;
    this.pending.delete(id);
    if (p.timer) clearTimeout(p.timer);
    if (frame.error)
      p.reject(new JsonRpcError(frame.error.code, frame.error.message, frame.error.data));
    else p.resolve(frame.result);
  }
}
