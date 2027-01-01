import { timingSafeEqual } from 'node:crypto';
import { createServer } from 'node:http';
import type { IncomingMessage, Server, ServerResponse } from 'node:http';
import type { AgentEngine, EngineEvent, HistoryMessage } from '@hearth/engine';

/*
 * 手机端 DeepSeek Harness 桥（docs/PHONE_AGENT.md）。
 *
 * 在 Termux 中运行，只监听 127.0.0.1：
 *   安卓 App ──HTTP/SSE（本机回环 + 配对密钥）──► 本桥 ──stdio JSON-RPC──► dsh --profile sdk
 *                                                                          ├─ 模型：云端 API（DeepSeek 等）
 *                                                                          └─ 工具：家里 Hearth 的 MCP（设备授权范围内）
 *
 * 协议与 Hearth 的对话接口保持一致（SSE 事件：text / tool_call / tool_result / done / error），
 * 安卓 App 复用同一个解析器。
 */

export interface BridgeOptions {
  engine: AgentEngine;
  /** App 与本桥之间的共享密钥（首次启动生成，用户在 App 中粘贴） */
  secret: string;
  host?: string;
  port?: number;
  /** 每轮的情境快照（来自家里 Hearth；拿不到时为 undefined） */
  context?: (input: string) => Promise<string | undefined>;
  log?: (msg: string) => void;
}

interface TurnBody {
  conversationId: string;
  input: string;
  history?: HistoryMessage[];
}

const MAX_BODY = 512 * 1024;

export function startBridge(opts: BridgeOptions): Promise<Server> {
  const log = opts.log ?? (() => undefined);
  const server = createServer((req, res) => {
    void handle(req, res).catch((err: unknown) => {
      log(`请求失败：${err instanceof Error ? err.message : String(err)}`);
      if (!res.headersSent) json(res, 500, { error: { code: 'internal', message: '桥内部错误' } });
      else res.end();
    });
  });

  async function handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
    // 只接受本机回环连接（再加一层密钥，防止同一台手机上的其他 App 调用）
    const remote = req.socket.remoteAddress ?? '';
    if (!['127.0.0.1', '::1', '::ffff:127.0.0.1'].includes(remote)) {
      json(res, 403, { error: { code: 'forbidden', message: '只接受本机连接' } });
      return;
    }
    if (!authorized(req.headers.authorization, opts.secret)) {
      json(res, 401, { error: { code: 'unauthorized', message: '配对密钥不正确' } });
      return;
    }
    const url = new URL(req.url ?? '/', 'http://localhost');

    if (req.method === 'GET' && url.pathname === '/health') {
      const h = await opts.engine.health();
      json(res, h.ok ? 200 : 503, { ok: h.ok, detail: h.detail ?? null, engine: opts.engine.id });
      return;
    }

    if (req.method === 'POST' && url.pathname === '/turn') {
      const body = await readJson<TurnBody>(req);
      if (
        !body ||
        typeof body.input !== 'string' ||
        !body.input.trim() ||
        typeof body.conversationId !== 'string'
      ) {
        json(res, 400, {
          error: { code: 'invalid_body', message: '需要 conversationId 与 input' },
        });
        return;
      }
      const ac = new AbortController();
      res.on('close', () => {
        if (!res.writableFinished) ac.abort();
      });
      res.writeHead(200, {
        'content-type': 'text/event-stream; charset=utf-8',
        'cache-control': 'no-cache',
        connection: 'keep-alive',
      });
      const heartbeat = setInterval(() => res.write(': ping\n\n'), 15_000);
      const send = (e: EngineEvent) =>
        res.write(`event: ${e.type}\ndata: ${JSON.stringify(e)}\n\n`);
      try {
        const context = await opts.context?.(body.input).catch(() => undefined);
        for await (const e of opts.engine.send(
          {
            memberId: 'phone',
            conversationId: body.conversationId,
            origin: 'user',
            history: (body.history ?? []).slice(-20),
            input: body.input,
            context,
          },
          ac.signal,
        )) {
          send(e);
          if (e.type === 'done' || e.type === 'error') break;
        }
      } finally {
        clearInterval(heartbeat);
        res.end();
      }
      return;
    }

    json(res, 404, { error: { code: 'not_found', message: '接口不存在' } });
  }

  return new Promise((resolve) => {
    server.listen(opts.port ?? 8765, opts.host ?? '127.0.0.1', () => resolve(server));
  });
}

function authorized(header: string | undefined, secret: string): boolean {
  const given = header?.startsWith('Bearer ') ? header.slice(7).trim() : '';
  const a = Buffer.from(given);
  const b = Buffer.from(secret);
  return a.length === b.length && timingSafeEqual(a, b);
}

function json(res: ServerResponse, status: number, body: unknown): void {
  res
    .writeHead(status, { 'content-type': 'application/json; charset=utf-8' })
    .end(JSON.stringify(body));
}

async function readJson<T>(req: IncomingMessage): Promise<T | undefined> {
  let size = 0;
  const chunks: Buffer[] = [];
  for await (const c of req) {
    const buf = c as Buffer;
    size += buf.length;
    if (size > MAX_BODY) return undefined;
    chunks.push(buf);
  }
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8')) as T;
  } catch {
    return undefined;
  }
}
