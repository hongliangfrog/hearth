import type { FastifyInstance } from 'fastify';
import { HearthError, fromLocalParts, localDayRange, toLocalParts } from '@hearth/core';
import { DEFAULT_DEVICE_CLOUD_BUDGET_TOKENS } from '@hearth/store';
import { personaCategory, readPersona } from '@hearth/mcp-server';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/*
 * 账户与数据（docs/ENTERPRISE_ROUNDS.md 第二、三轮）：
 *   GET    /api/v1/usage              模型用量：今天 / 本月，按用途拆分（全家）
 *   GET    /api/v1/devices            我的设备
 *   DELETE /api/v1/devices/:id        移除设备（吊销令牌）
 *   GET    /api/v1/export             导出我的数据（JSON）
 *   POST   /api/v1/steward/reset      清除管家的学习（观察、规矩、画像、自约时间）
 */

const idParam = z.object({ id: z.string().min(1).max(64) });

/** 用途 → 中文。未知的原样显示。导出供测试与客户端对照。 */
export const PURPOSE_LABEL: Record<string, string> = {
  native: '对话',
  butler: '对话',
  'butler-think': '管家工作与交代的事',
  direct: '手机直连',
  vision: '看图',
  observe: '截图转写',
  title: '起标题',
  polish: '推送润色',
  guardian: '安全复核',
  memory: '语义记忆',
  'smart-extract': '整理随手交代',
};

export function registerAccountRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  // ---------------- 用量（R2.1） ----------------

  app.get('/api/v1/usage', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const now = new Date();
    const today = localDayRange(now, ctx.household.timezone).start;
    const lp = toLocalParts(now, ctx.household.timezone);
    const month = fromLocalParts(
      { year: lp.year, month: lp.month, day: 1, hour: 0, minute: 0, second: 0 },
      ctx.household.timezone,
    );
    const label = (u: ReturnType<typeof ctx.store.audit.usage>) => ({
      ...u,
      byPurpose: u.byPurpose.map((b) => ({ ...b, label: PURPOSE_LABEL[b.purpose] ?? b.purpose })),
    });
    // 各来源的月度预算（配置了 monthlyTokenBudget 的）
    const budgets = ctx.models
      .snapshot()
      .map((s) => {
        const cfg = ctx.models.config.providers.find((x) => x.id === s.id);
        return cfg?.monthlyTokenBudget
          ? {
              provider: s.id,
              budget: cfg.monthlyTokenBudget,
              used: ctx.store.audit.tokensUsedSince(s.id, month),
            }
          : undefined;
      })
      .filter((x): x is { provider: string; budget: number; used: number } => x !== undefined);
    return {
      today: label(ctx.store.audit.usage(p.householdId, today)),
      month: label(ctx.store.audit.usage(p.householdId, month)),
      budgets,
    };
  });

  // ---------------- 手机直连用量回传（docs/shengji/UPGRADE_REQUIREMENTS.md C-5） ----------------

  const deviceUsageBody = z
    .object({
      provider: z.string().min(1).max(100).describe('直连的供应商标识，例如 dashscope'),
      model: z.string().max(100).optional(),
      tokensIn: z.number().int().min(0).max(10_000_000),
      tokensOut: z.number().int().min(0).max(10_000_000),
      /** 本批合并上报的调用次数（手机可攒一批离线轮次一次上报） */
      calls: z.number().int().min(1).max(1000).default(1),
      /** 本批出网请求中被端侧隐私守卫打码的消息条数（审计可见） */
      redacted: z.number().int().min(0).max(10_000).optional(),
      /** 发生时间；离线期间攒下的轮次补报时填写 */
      at: z.string().datetime().optional(),
    })
    .strict();
  app.post('/api/v1/usage/device', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const body = parseBody(deviceUsageBody, req.body);
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `device:${p.tokenId}`,
      action: 'llm.request',
      decision: 'ok',
      zone: 'cloud',
      provider: body.provider,
      model: body.model,
      tokensIn: body.tokensIn,
      tokensOut: body.tokensOut,
      detail: { source: 'device_direct', calls: body.calls, redacted: body.redacted ?? 0 },
    });
    // 直连预算：所有设备合计，按月；null 表示不设上限
    const s = ctx.store.settings.get(ctx.household.id);
    const budget =
      s.deviceCloudBudgetTokens === undefined
        ? DEFAULT_DEVICE_CLOUD_BUDGET_TOKENS
        : s.deviceCloudBudgetTokens;
    const monthStart = (() => {
      const d = localDayRange(new Date(), ctx.household.timezone).start;
      d.setDate(1);
      d.setHours(0, 0, 0, 0);
      return d;
    })();
    const used = ctx.store.audit.deviceTokensUsed(p.householdId, monthStart);
    return {
      month: { tokens: used },
      budget:
        budget === null
          ? { tokens: null, used, exceeded: false }
          : {
              tokens: budget,
              used,
              percent: Math.min(100, Math.round((used / budget) * 100)),
              exceeded: used >= budget,
            },
    };
  });

  // ---------------- 我的设备（R2.2） ----------------

  app.get('/api/v1/devices', { preHandler: auth }, async (req) => {
    const p = principalOf(req);
    const devices = ctx.store.tokens
      .list(p.householdId)
      .filter(
        (t) =>
          t.memberId === p.memberId &&
          !t.revokedAt &&
          (t.kind === 'device' || t.label.startsWith('phone-dsh:')),
      )
      .map((t) => ({
        id: t.id,
        label: t.label.startsWith('phone-dsh:') ? '手机上的 DeepSeek Harness' : t.label,
        kind: t.kind,
        createdAt: t.createdAt,
        lastUsedAt: t.lastUsedAt,
        current: t.id === p.tokenId,
      }));
    return { devices };
  });

  app.delete('/api/v1/devices/:id', { preHandler: auth }, async (req, reply) => {
    const p = principalOf(req);
    const { id } = idParam.parse(req.params);
    const t = ctx.store.tokens.list(p.householdId).find((x) => x.id === id);
    // 只能移除自己的设备
    if (!t || t.memberId !== p.memberId || t.revokedAt)
      throw new HearthError('not_found', '设备不存在', 404);
    ctx.store.tokens.revoke(id);
    ctx.store.audit.write({
      householdId: p.householdId,
      memberId: p.memberId,
      actor: `member:${p.memberId}`,
      action: 'device.revoke',
      decision: 'ok',
      target: id,
    });
    return reply.status(204).send();
  });

  // ---------------- 导出我的数据（R3.1） ----------------

  app.get('/api/v1/export', { preHandler: auth }, async (req, reply) => {
    const scope = scopeOf(req);
    const s = ctx.store;
    const member = s.households.getMember(scope.memberId);
    const data = {
      exportedAt: new Date().toISOString(),
      household: ctx.household.name,
      member: member?.name,
      memories: s.memories
        .search(scope, '', 10_000)
        .filter((m) => m.ownerMemberId === scope.memberId),
      reminders: s.reminders.list(scope, { status: 'all', limit: 10_000 }),
      matters: s.matters.list(scope, { status: 'all', limit: 10_000 }),
      plans: s.plans.list(scope, 'all'),
      routines: s.routines.list(scope, true),
      portrait: readPersona(s, scope.householdId, scope.memberId),
      stewardNotes: s.steward.notes(scope, 1000),
      transactions: s.finance.list(scope, new Date(0), new Date(Date.now() + 86_400_000), 100_000),
      budgets: s.budgets.list(scope),
    };
    s.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'data.export',
      decision: 'ok',
    });
    const day = new Date().toISOString().slice(0, 10);
    return reply
      .header('content-disposition', `attachment; filename="hearth-export-${day}.json"`)
      .header('content-type', 'application/json; charset=utf-8')
      .send(JSON.stringify(data, null, 2));
  });

  // ---------------- 清除管家的学习（R3.2） ----------------

  const resetBody = z.object({ confirm: z.literal('清除') }).strict();
  /** 清空观察流、做事规矩、画像、自约时间。记忆、提醒、事务、账目不动（在各自页面删除）。 */
  app.post('/api/v1/steward/reset', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    parseBody(resetBody, req.body);
    const s = ctx.store;
    const counts = s.db.transaction(() => {
      const q = (sql: string) => s.db.prepare(sql).run(scope.householdId, scope.memberId).changes;
      return {
        observations: q('DELETE FROM observation WHERE household_id = ? AND member_id = ?'),
        notes: q('DELETE FROM steward_note WHERE household_id = ? AND member_id = ?'),
        wakes: q('DELETE FROM steward_wake WHERE household_id = ? AND member_id = ?'),
        portrait: s.db
          .prepare('DELETE FROM profile_fact WHERE household_id = ? AND category = ?')
          .run(scope.householdId, personaCategory(scope.memberId)).changes,
      };
    })();
    s.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'steward.reset',
      decision: 'ok',
      detail: counts,
    });
    return counts;
  });
}
