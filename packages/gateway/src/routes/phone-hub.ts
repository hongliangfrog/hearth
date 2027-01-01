import { createHash } from 'node:crypto';
import { HearthError } from '@hearth/core';
import type { FastifyInstance } from 'fastify';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/**
 * 家庭枢纽（系统收敛 P2，拓扑 C；契约 X3：contracts/x3/）：
 *
 * - POST /api/v1/replica/push    手机数据的副本（手机是主本，D5）。HLC 大者胜；opId 幂等；live 给出时删掉手机已删的行
 * - GET  /api/v1/replica/status  副本各表条数和最大 HLC（手机核对「断网一天回来 0 丢 0 重」）
 * - PUT/GET /api/v1/backup/key   备份密钥托管（D2）。只有管理员能读写
 * - PUT  /api/v1/backup/blob     加密后的整机备份（这里只见密文），每人保留最近 7 份
 * - GET  /api/v1/backup/blob/latest  换机恢复：取最新一份密文
 *
 * 手机在外面连不上时这些都不影响使用（D1）：手机只在连得上时推，失败下次再推。
 */
const B64 = /^[A-Za-z0-9+/]+={0,2}$/;
const hlc = z.string().regex(/^\d{13}-\d{5}-.+$/);

const recRow = z
  .object({
    id: z.string(),
    kind: z.string(),
    status: z.string(),
    title: z.string(),
    body: z.string(),
    due: z.number().int().nullable().optional(),
    amountCents: z.number().int().nullable().optional(),
    source: z.string(),
    sourceRef: z.string().nullable().optional(),
    dedupe: z.string().nullable().optional(),
    data: z.record(z.unknown()),
    createdAt: z.number().int(),
    updatedAt: z.number().int(),
  })
  .strict();
const chunkRow = z
  .object({
    id: z.string(),
    source: z.string(),
    title: z.string(),
    date: z.string(),
    sensitivity: z.enum(['public', 'family', 'private', 'secret']),
    text: z.string(),
    createdAt: z.number().int(),
  })
  .strict();
/** 大模型调用摘要：只有计数和规则 ID，不能有任何正文（.strict() 拒绝多出来的字段） */
const auditRow = z
  .object({
    at: z.string().datetime({ offset: true }),
    model: z.string().max(80),
    zone: z.enum(['cloud', 'device', 'home']),
    tools: z.array(z.string().regex(/^[a-z][a-z0-9_]{1,60}$/)).max(40),
    messages: z.number().int().min(0),
    chars: z.number().int().min(0),
    masked: z.record(z.string().regex(/^[a-z_]{2,40}$/), z.number().int().min(0)),
    latencyMs: z.number().int().min(0).optional(),
    ok: z.boolean(),
  })
  .strict();

const op = z
  .object({
    opId: z.string().min(3).max(160),
    hlc,
    tbl: z.enum(['rec', 'chunk', 'audit']),
    pk: z.string().min(1).max(160),
    kind: z.enum(['upsert', 'delete']),
    row: z.record(z.unknown()).nullable(),
  })
  .strict()
  .superRefine((o, c) => {
    if (o.kind === 'delete') {
      if (o.row !== null) c.addIssue({ code: 'custom', message: `${o.opId}: delete 不能带 row` });
      if (o.tbl === 'audit') c.addIssue({ code: 'custom', message: `${o.opId}: audit 只能追加` });
      return;
    }
    const r = (o.tbl === 'rec' ? recRow : o.tbl === 'chunk' ? chunkRow : auditRow).safeParse(o.row);
    if (!r.success) c.addIssue({ code: 'custom', message: `${o.opId}: ${o.tbl} 行不合契约：${r.error.issues[0]?.path.join('.')} ${r.error.issues[0]?.message}` });
  });

export const replicaPushBody = z
  .object({
    deviceId: z.string().regex(/^[A-Za-z0-9-]{3,40}$/),
    ops: z.array(op).max(500),
    live: z.object({ rec: z.array(z.string()).optional(), chunk: z.array(z.string()).optional() }).strict().optional(),
  })
  .strict();

export const backupMeta = z
  .object({
    v: z.literal(1),
    alg: z.literal('A256GCM'),
    ivB64: z.string().regex(/^[A-Za-z0-9+/]{16}$/),
    createdAt: z.string().datetime({ offset: true }),
    plainBytes: z.number().int().min(1),
    sha256OfCipher: z.string().regex(/^[0-9a-f]{64}$/),
    deviceId: z.string().optional(),
  })
  .strict();
export const backupBlobBody = z.object({ meta: backupMeta, cipherB64: z.string().min(4).regex(B64) }).strict();
export const backupKeyBody = z
  .object({ alg: z.literal('A256GCM'), keyB64: z.string().regex(/^[A-Za-z0-9+/]{43}=$/), createdAt: z.string().datetime({ offset: true }) })
  .strict();

/** 手机据此判断这台 hearthd 支持哪些新接口（键不存在 = 不支持，手机行为与以前一样）。 */
export const PHONE_HUB_CONTRACTS = { x3: 1, replica: 1, backup: 1 } as const;

export function registerPhoneHubRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };
  const requireAdmin = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    if (ctx.store.households.getMember(p.memberId)?.role !== 'admin') throw new HearthError('forbidden', '只有管理员能托管或取回备份密钥', 403);
    return p;
  };

  app.post('/api/v1/replica/push', { preHandler: auth, bodyLimit: 8 * 1024 * 1024 }, async (req) => {
    const body = parseBody(replicaPushBody, req.body);
    const scope = scopeOf(req);
    const res = ctx.store.phoneHub.push(scope, body.deviceId, body.ops, body.live);
    if (res.accepted || res.pruned) {
      ctx.store.audit.write({
        householdId: scope.householdId,
        memberId: scope.memberId,
        actor: `member:${scope.memberId}`,
        action: 'replica.push',
        decision: 'ok',
        detail: { device: body.deviceId, accepted: res.accepted, duplicate: res.duplicate, stale: res.stale, pruned: res.pruned, rejected: res.rejected.length },
      });
    }
    return res;
  });

  app.get('/api/v1/replica/status', { preHandler: auth }, async (req) => ctx.store.phoneHub.status(scopeOf(req)));

  app.put('/api/v1/backup/key', { preHandler: auth }, async (req) => {
    const p = requireAdmin(req);
    const body = parseBody(backupKeyBody, req.body);
    ctx.store.phoneHub.putKey(p.memberId, body);
    ctx.store.audit.write({ householdId: p.householdId, memberId: p.memberId, actor: `member:${p.memberId}`, action: 'backup.key.put', decision: 'ok', detail: {} });
    return { ok: true };
  });

  app.get('/api/v1/backup/key', { preHandler: auth }, async (req) => {
    const p = requireAdmin(req);
    const key = ctx.store.phoneHub.getKey(p.memberId);
    if (!key) throw new HearthError('not_found', '这里没有托管的备份密钥', 404);
    ctx.store.audit.write({ householdId: p.householdId, memberId: p.memberId, actor: `member:${p.memberId}`, action: 'backup.key.get', decision: 'ok', detail: {} });
    return key;
  });

  app.put('/api/v1/backup/blob', { preHandler: auth, bodyLimit: 48 * 1024 * 1024 }, async (req) => {
    const body = parseBody(backupBlobBody, req.body);
    const cipher = Buffer.from(body.cipherB64, 'base64');
    if (createHash('sha256').update(cipher).digest('hex') !== body.meta.sha256OfCipher) {
      throw new HearthError('bad_request', '备份密文和校验值对不上（传输中损坏？），没有保存', 400);
    }
    const scope = scopeOf(req);
    const r = ctx.store.phoneHub.putBackup(scope, body.meta, cipher);
    ctx.store.audit.write({ householdId: scope.householdId, memberId: scope.memberId, actor: `member:${scope.memberId}`, action: 'backup.blob.put', decision: 'ok', detail: { bytes: cipher.length, kept: r.kept } });
    return { id: r.id, kept: r.kept };
  });

  app.get('/api/v1/backup/blob/latest', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const b = ctx.store.phoneHub.latestBackup(scope.memberId);
    if (!b) throw new HearthError('not_found', '家里还没有这台手机的备份', 404);
    return { meta: b.meta, cipherB64: b.cipher.toString('base64'), createdAt: b.createdAt };
  });
}
