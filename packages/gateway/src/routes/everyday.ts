import type { FastifyInstance } from 'fastify';
import { HearthError } from '@hearth/core';
import { budgetStatus, parseStatement, undoJournalEntry } from '@hearth/butler';
import { LEVEL_LABEL } from '@hearth/policy';
import { TOTAL_BUDGET } from '@hearth/store';
import type { TokenScope } from '@hearth/store';
import { z } from 'zod';
import { toolOfJournalKind } from '../autonomy.js';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

const idParam = z.object({ id: z.string().min(1).max(80) });

/**
 * M1 日常能力接口（docs/CAPABILITY_GAPS.md）：
 * 预算与订阅、账单导入、改分类、撤销管家动作、日历同步、家庭成员与邀请、自检与备份。
 */
export function registerEverydayRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const tz = ctx.household.timezone;
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };
  const requireAdmin = (memberId: string) => {
    if (ctx.store.households.getMember(memberId)?.role !== 'admin')
      throw new HearthError('forbidden', '只有管理员可以执行此操作', 403);
  };

  // ---------------- 预算 ----------------

  app.get('/api/v1/budgets', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    return {
      total: TOTAL_BUDGET,
      budgets: ctx.store.budgets.list(scope),
      status: budgetStatus(ctx.store, scope, tz),
    };
  });

  const budgetBody = z
    .object({
      category: z.string().min(1).max(20),
      monthlyAmount: z.number().positive().max(10_000_000),
    })
    .strict();
  app.put('/api/v1/budgets', { preHandler: auth }, async (req) => {
    const { category, monthlyAmount } = parseBody(budgetBody, req.body);
    const scope = scopeOf(req);
    ctx.store.budgets.set(scope, category, monthlyAmount);
    return { budgets: ctx.store.budgets.list(scope), status: budgetStatus(ctx.store, scope, tz) };
  });

  app.delete('/api/v1/budgets/:category', { preHandler: auth }, async (req, reply) => {
    const { category } = z.object({ category: z.string().min(1).max(20) }).parse(req.params);
    if (!ctx.store.budgets.remove(scopeOf(req), category))
      throw new HearthError('not_found', '预算不存在', 404);
    return reply.status(204).send();
  });

  app.get('/api/v1/finance/budget-status', { preHandler: auth }, async (req) => ({
    status: budgetStatus(ctx.store, scopeOf(req), tz),
  }));

  app.get('/api/v1/finance/subscriptions', { preHandler: auth }, async (req) => {
    const list = ctx.store.finance.recurring(scopeOf(req), new Date());
    return {
      subscriptions: list,
      monthlyTotal: Math.round(list.reduce((s, x) => s + x.amount, 0) * 100) / 100,
    };
  });

  // ---------------- 账单导入与改分类 ----------------

  const importBody = z
    .object({
      /** 已解码为 UTF-8 的账单文本（GBK 由手机端转码） */
      content: z
        .string()
        .min(10)
        .max(8 * 1024 * 1024),
      source: z.enum(['alipay', 'wechat', 'bank', 'auto']).default('auto'),
      /** 只解析不写入，用于导入前预览 */
      dryRun: z.boolean().default(false),
    })
    .strict();
  app.post(
    '/api/v1/finance/import',
    { preHandler: auth, bodyLimit: 10 * 1024 * 1024 },
    async (req) => {
      const p = principalOf(req);
      const body = parseBody(importBody, req.body);
      let parsed;
      try {
        parsed = parseStatement(body.content, body.source, tz);
      } catch (err) {
        throw new HearthError(
          'invalid_statement',
          err instanceof Error ? err.message : '无法识别的账单格式',
          400,
        );
      }
      const scope = { householdId: p.householdId, memberId: p.memberId };
      const counts = { added: 0, duplicate: 0, matched: 0 };
      if (!body.dryRun) {
        ctx.store.db.transaction(() => {
          for (const t of parsed.txns) {
            const r = ctx.store.finance.importTxn(scope, { ...t, source: parsed.source });
            counts[r]++;
          }
        })();
        if (counts.added > 0) {
          ctx.store.journal.add(scope, {
            kind: 'txn.recorded',
            summary: `导入${label(parsed.source)}账单：新增 ${counts.added} 笔`,
          });
        }
        ctx.store.audit.write({
          householdId: p.householdId,
          memberId: p.memberId,
          actor: `member:${p.memberId}`,
          action: 'finance.import',
          decision: 'ok',
          detail: { source: parsed.source, ...counts, skipped: parsed.skipped },
        });
      }
      return {
        source: parsed.source,
        parsed: parsed.txns.length,
        skipped: parsed.skipped,
        ...counts,
        preview: body.dryRun ? parsed.txns.slice(0, 20) : undefined,
      };
    },
  );

  const txnPatch = z.object({ category: z.string().min(1).max(20) }).strict();
  app.patch('/api/v1/finance/txns/:id', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const { category } = parseBody(txnPatch, req.body);
    const r = ctx.store.finance.recategorize(scopeOf(req), id, category);
    if (!r) throw new HearthError('not_found', '账目不存在', 404);
    return { id, category, previous: r.previous, merchant: r.merchant };
  });

  // ---------------- 撤销 ----------------

  app.post('/api/v1/journal/:id/undo', { preHandler: auth }, async (req) => {
    const { id } = idParam.parse(req.params);
    const r = undoJournalEntry(ctx.store, scopeOf(req), id, {
      onMatterReopened: (scope, m) => ctx.butler.engine.plan(scope, m),
    });
    if (!r.ok) {
      const status = r.reason === 'not_found' ? 404 : 409;
      const msg: Record<typeof r.reason, string> = {
        not_found: '记录不存在',
        not_undoable: '这条记录不能撤销',
        already_undone: '已经撤销过了',
        target_missing: '对应的内容已经不存在了',
      };
      throw new HearthError(r.reason, msg[r.reason], status);
    }
    // 撤销 = 最强的“做错了”信号（docs/LEAP.md L4.2），每周复盘时管家会看到
    const scope = scopeOf(req);
    const entry = ctx.store.journal.get(scope, id);
    ctx.store.actionFeedback.add(scope, {
      targetType: 'journal',
      targetId: id,
      kind: entry?.kind ?? null,
      signal: 'undone',
    });
    // 放手档位（需求 12.3）：撤销一次，这一类降一档，并写一条做事规矩
    if (entry && ctx.autonomy) {
      ctx.autonomy.onUndo(scope, toolOfJournalKind(entry.kind), entry.summary.slice(0, 40));
    }
    return r;
  });

  // ---------------- 放手档位 ----------------

  app.get('/api/v1/autonomy', { preHandler: auth }, async (req) => {
    if (!ctx.autonomy) return { enabled: false };
    return { enabled: true, labels: LEVEL_LABEL, ...ctx.autonomy.snapshot(scopeOf(req)) };
  });

  const autonomyBody = z
    .object({
      category: z.enum(['default', 'reminder', 'finance', 'matter', 'memory', 'family', 'device', 'other']),
      level: z.number().int().min(0).max(5),
    })
    .strict();
  app.put('/api/v1/autonomy', { preHandler: auth }, async (req) => {
    if (!ctx.autonomy) throw new HearthError('not_available', '放手档位未启用', 404);
    const { category, level } = parseBody(autonomyBody, req.body);
    ctx.autonomy.setLevel(scopeOf(req), category, level);
    return { enabled: true, labels: LEVEL_LABEL, ...ctx.autonomy.snapshot(scopeOf(req)) };
  });

  /** 主人点了升档提议的“好”：这一类升一档。 */
  app.post('/api/v1/autonomy/upgrade', { preHandler: auth }, async (req) => {
    if (!ctx.autonomy) throw new HearthError('not_available', '放手档位未启用', 404);
    const { category } = parseBody(z.object({ category: z.enum(['reminder', 'finance', 'matter', 'memory', 'family', 'device', 'other']) }).strict(), req.body);
    const level = ctx.autonomy.acceptUpgrade(scopeOf(req), category);
    return { category, level, label: LEVEL_LABEL[level] };
  });

  // ---------------- 日历 ----------------

  const calendarBody = z
    .object({
      from: z.string().datetime(),
      to: z.string().datetime(),
      events: z
        .array(
          z
            .object({
              eventId: z.string().min(1).max(200),
              title: z.string().max(500),
              location: z.string().max(500).nullish(),
              startAt: z.string().datetime(),
              endAt: z.string().datetime(),
              allDay: z.boolean().default(false),
            })
            .strict(),
        )
        .max(2000),
    })
    .strict();
  /** 手机上报一个时间窗口内的日历（替换镜像）。只读同步：管家不改手机日历。 */
  app.put('/api/v1/calendar', { preHandler: auth, bodyLimit: 4 * 1024 * 1024 }, async (req) => {
    const body = parseBody(calendarBody, req.body);
    const from = new Date(body.from);
    const to = new Date(body.to);
    if (to <= from || to.getTime() - from.getTime() > 120 * 86_400_000)
      throw new HearthError('invalid_window', '同步窗口不正确（最长 120 天）', 400);
    const r = ctx.store.calendar.replaceWindow(
      scopeOf(req),
      from,
      to,
      body.events.map((e) => ({ ...e, location: e.location ?? null })),
    );
    return r;
  });

  const calendarQuery = z.object({ days: z.coerce.number().int().min(1).max(60).default(7) });
  app.get('/api/v1/calendar', { preHandler: auth }, async (req) => {
    const { days } = calendarQuery.parse(req.query);
    const from = new Date();
    return {
      events: ctx.store.calendar.list(
        scopeOf(req),
        from,
        new Date(from.getTime() + days * 86_400_000),
      ),
    };
  });

  // ---------------- 家庭成员与邀请 ----------------

  app.get('/api/v1/members', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const devices = ctx.store.tokens
      .list(p.householdId)
      .filter((t) => t.kind === 'device' && !t.revokedAt);
    return {
      members: ctx.store.households.listMembers(p.householdId).map((m) => ({
        ...m,
        devices: devices.filter((d) => d.memberId === m.id).length,
        me: m.id === p.memberId,
      })),
    };
  });

  const memberBody = z
    .object({
      name: z.string().min(1).max(40),
      role: z.enum(['adult', 'teen', 'child', 'elder']).default('adult'),
    })
    .strict();
  app.post('/api/v1/members', { preHandler: auth }, async (req, reply) => {
    const p = principalOf(req);
    requireAdmin(p.memberId);
    const body = parseBody(memberBody, req.body);
    const { id } = ctx.store.members.add(p.householdId, body);
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'member.add',
      decision: 'ok',
      target: id,
    });
    return reply.status(201).send(ctx.store.households.getMember(id));
  });

  const renameBody = z.object({ name: z.string().min(1).max(40) }).strict();
  app.patch('/api/v1/members/:id', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const { id } = idParam.parse(req.params);
    // 自己可以改自己的称呼；改别人需要管理员
    if (id !== p.memberId) requireAdmin(p.memberId);
    const { name } = parseBody(renameBody, req.body);
    if (!ctx.store.members.rename(p.householdId, id, name))
      throw new HearthError('not_found', '成员不存在', 404);
    return ctx.store.households.getMember(id);
  });

  /** 管理员为成员生成一次性邀请码（24 小时有效），成员在自己手机上输入即可配对。 */
  app.post('/api/v1/members/:id/invite', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    requireAdmin(p.memberId);
    const { id } = idParam.parse(req.params);
    const m = ctx.store.households.getMember(id);
    if (!m || m.householdId !== p.householdId)
      throw new HearthError('not_found', '成员不存在', 404);
    const invite = ctx.store.members.invite(p.householdId, id);
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'member.invite',
      decision: 'ok',
      target: id,
    });
    return { member: m, ...invite };
  });

  // 兑换邀请码不需要令牌：按来源地址限速，防止枚举
  const attempts = new Map<string, { n: number; resetAt: number }>();
  const redeemBody = z
    .object({
      code: z.string().min(6).max(40),
      deviceName: z.string().min(1).max(60).default('手机'),
    })
    .strict();
  app.post('/api/v1/pair/redeem', async (req) => {
    const now = Date.now();
    const a = attempts.get(req.ip);
    if (a && a.resetAt > now && a.n >= 10)
      throw new HearthError('rate_limited', '尝试次数过多，请 10 分钟后再试', 429);
    if (!a || a.resetAt <= now) attempts.set(req.ip, { n: 1, resetAt: now + 10 * 60_000 });
    else a.n++;
    if (attempts.size > 1000)
      for (const [k, v] of attempts) if (v.resetAt <= now) attempts.delete(k);

    const { code, deviceName } = parseBody(redeemBody, req.body);
    const r = ctx.store.members.redeem(code);
    if (!r) throw new HearthError('invalid_code', '邀请码无效或已过期', 400);
    const member = ctx.store.households.getMember(r.memberId);
    const scopes: TokenScope[] = ['api'];
    const { id, token } = ctx.store.tokens.issue({
      kind: 'device',
      householdId: r.householdId,
      memberId: r.memberId,
      label: deviceName,
      scopes,
    });
    ctx.store.audit.write({
      householdId: r.householdId,
      memberId: r.memberId,
      actor: `member:${r.memberId}`,
      action: 'pair.redeem',
      decision: 'ok',
      target: id,
    });
    return {
      token,
      tokenId: id,
      member,
      household: { id: ctx.household.id, name: ctx.household.name },
    };
  });

  // ---------------- 自检与备份 ----------------

  app.get('/api/v1/system/health', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    requireAdmin(p.memberId);
    const fresh = z.object({ fresh: z.coerce.boolean().default(false) }).parse(req.query).fresh;
    const report =
      fresh || !ctx.butler.selfCheck.latest()
        ? await ctx.butler.selfCheck.run()
        : ctx.butler.selfCheck.latest();
    return { ...report, backups: ctx.backups?.list().slice(0, 5) ?? [] };
  });

  app.post('/api/v1/system/backup', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    requireAdmin(p.memberId);
    if (!ctx.backups)
      throw new HearthError('backup_disabled', '未启用备份（config: backup.enabled）', 409);
    return ctx.backups.run();
  });
}

function label(source: string): string {
  return source === 'alipay' ? '支付宝' : source === 'wechat' ? '微信' : '银行';
}
