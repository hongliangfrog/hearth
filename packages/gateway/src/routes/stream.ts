import type { FastifyInstance } from 'fastify';
import { storeEvents } from '@hearth/store';
import type { StoreEvent } from '@hearth/store';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';

/*
 * 实时通道（docs/LEAP.md L3.1）：
 *   GET /api/v1/stream   SSE 长连接。有新通知、新待确认、新设备指令时发一条 “event: <type>”，
 *                        手机收到后调用原有接口拉取。事件不带内容，内容仍按权限读取。
 *
 * 心跳 45 秒一次（: ping），比多数运营商 NAT 的空闲超时短。
 * 同一类型的事件 1 秒内合并，避免管家一次写多条时手机连拉多次。
 */
const HEARTBEAT_MS = 45_000;
const COALESCE_MS = 1_000;

export function registerStreamRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');

  app.get('/api/v1/stream', { preHandler: auth }, async (req, reply) => {
    const p = principalOf(req);
    reply.hijack();
    const res = reply.raw;
    res.writeHead(200, {
      'content-type': 'text/event-stream; charset=utf-8',
      'cache-control': 'no-cache, no-transform',
      connection: 'keep-alive',
      // 反向代理（Caddy / nginx）不要缓冲
      'x-accel-buffering': 'no',
    });
    const write = (chunk: string) => {
      if (!res.writableEnded) res.write(chunk);
    };
    write(`event: hello\ndata: {"at":"${new Date().toISOString()}"}\n\n`);

    const pending = new Set<StoreEvent['type']>();
    let flushTimer: NodeJS.Timeout | undefined;
    const flush = () => {
      flushTimer = undefined;
      for (const type of pending) write(`event: ${type}\ndata: {}\n\n`);
      pending.clear();
    };
    const unsubscribe = storeEvents.subscribe(p.householdId, p.memberId, (e) => {
      pending.add(e.type);
      flushTimer ??= setTimeout(flush, COALESCE_MS);
    });
    const heartbeat = setInterval(() => write(': ping\n\n'), HEARTBEAT_MS);

    const close = () => {
      clearInterval(heartbeat);
      if (flushTimer) clearTimeout(flushTimer);
      unsubscribe();
      if (!res.writableEnded) res.end();
    };
    req.raw.on('close', close);
    res.on('error', close);
  });
}
