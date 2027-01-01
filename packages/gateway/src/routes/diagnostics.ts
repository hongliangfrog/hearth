import type { FastifyInstance } from 'fastify';
import { monthOf } from '@hearth/model-gateway';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { judgePerformance, toTraceLine } from '../diagnostics.js';
import { deliveryStats } from '../delivery-stats.js';

/**
 * 诊断接口（需求 20、18.4）：
 *   GET /api/v1/diagnostics           端点、引擎与 DSH 健康、镜像闹钟与漏发、最近 20 轮、性能目标
 *   GET /api/v1/usage/cost?month=YYYY-MM   月度模型费用（设置页展示）
 */
export function registerDiagnosticsRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const scopeOf = (req: Parameters<typeof principalOf>[0]) => {
    const p = principalOf(req);
    return { householdId: p.householdId, memberId: p.memberId };
  };

  app.get('/api/v1/diagnostics', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const engines = await Promise.all(
      ctx.engines.list().map(async (e) => {
        const h = await e.health().catch((err: unknown) => ({ ok: false, detail: String(err) }));
        const health = ctx.store.engineHealth.get(e.id);
        // 监督器的实时结论（是否正在熔断、熔断期用谁）：诊断页要说「现在是谁在处理」
        const sup = ctx.supervisor?.status(e.id);
        return {
          id: e.id,
          ok: h.ok,
          detail: h.detail ?? null,
          isDefault: e.id === ctx.defaultEngine(),
          failures: sup?.failures ?? health?.failures ?? 0,
          fallbackUntil: sup?.fallbackUntil ?? health?.fallbackUntil ?? null,
          tripped: sup?.tripped ?? false,
          lastError: health?.lastError ?? null,
          fallbackEngineId: sup?.fallbackEngineId ?? null,
        };
      }),
    );
    const latency = ctx.store.traces.latency(scope, 200);
    const traces = ctx.store.traces.recent(scope, 20).map(toTraceLine);
    const month = ctx.store.modelUsage.month(scope.householdId, monthOf(new Date()));
    const budget = ctx.config.cost.monthlyBudgetCny;
    return {
      serverTime: new Date().toISOString(),
      runtime: { kind: ctx.config.runtime.kind, nodeId: ctx.replication?.nodeId ?? null },
      engines,
      models: ctx.models.snapshot().map((m) => ({
        id: m.id,
        healthy: m.healthy,
        zone: m.effectiveZone,
        lastError: m.lastError ?? null,
      })),
      reminders: {
        misses: ctx.store.reminderFires.misses(scope, 20),
        recentFires: ctx.store.reminderFires.recentFires(scope, 20),
      },
      replication: ctx.replication ? ctx.replication.getStatus() : { enabled: false },
      cost: { month: month.totalCny, budget, byTier: month.byTier },
      performance: judgePerformance({
        n: latency.n,
        firstTokenP50: latency.firstTokenP50,
        totalP50: latency.totalP50,
        coldStartMs: null,
      }),
      traces,
      // E1-09：送达时延分位数（可选字段，旧客户端忽略即可）
      delivery: deliveryStats.summary(),
    };
  });

  app.get('/api/v1/usage/cost', { preHandler: auth }, async (req) => {
    const scope = scopeOf(req);
    const { month } = z
      .object({ month: z.string().regex(/^\d{4}-\d{2}$/).optional() })
      .parse(req.query);
    const ym = month ?? monthOf(new Date());
    const data = ctx.store.modelUsage.month(scope.householdId, ym);
    return { month: ym, budgetCny: ctx.config.cost.monthlyBudgetCny, ...data };
  });
}
