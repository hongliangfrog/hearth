import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/**
 * 两核复制接口（需求 17）：
 *   POST /api/v1/repl/push   对端推来一批操作
 *   GET  /api/v1/repl/pull   对端来拉本节点的操作（?after=<游标>）
 *   GET  /api/v1/repl/status 状态与最近冲突（诊断页）
 * 只有管理员令牌能访问；接收端按本家庭过滤（见 applyOps）。
 */
const opSchema = z.object({
  opId: z.string().min(3).max(80),
  nodeId: z.string().min(3).max(40),
  hlc: z.string().regex(/^\d{13}-\d{5}-.+$/),
  tbl: z.string().min(1).max(40),
  pk: z.string().min(1).max(80),
  kind: z.enum(['upsert', 'delete']),
  row: z.record(z.unknown()).nullable(),
  changed: z.array(z.string()).nullable(),
  createdAt: z.string(),
});
const pushBody = z.object({ nodeId: z.string().min(3).max(40), ops: z.array(opSchema).max(1000) }).strict();

export function registerReplicationRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const admin = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    if (ctx.store.households.getMember(p.memberId)?.role !== 'admin')
      throw new HearthError('forbidden', '只有管理员可以同步数据', 403);
  };
  const need = () => {
    if (!ctx.replication) throw new HearthError('not_available', '未启用两核复制', 404);
    return ctx.replication;
  };

  app.post('/api/v1/repl/push', { preHandler: auth, bodyLimit: 8 * 1024 * 1024 }, async (req) => {
    admin(req);
    const { ops } = parseBody(pushBody, req.body);
    return need().receive(ops);
  });

  app.get('/api/v1/repl/pull', { preHandler: auth }, async (req) => {
    admin(req);
    const { after } = z.object({ after: z.coerce.number().int().min(0).default(0) }).parse(req.query);
    return need().serve(after);
  });

  app.get('/api/v1/repl/status', { preHandler: auth }, async (req) => {
    admin(req);
    if (!ctx.replication) return { enabled: false };
    return { ...ctx.replication.getStatus(), conflicts: ctx.replication.recentConflicts(20) };
  });
}
