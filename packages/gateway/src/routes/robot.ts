import { HearthError } from '@hearth/core';
import type { FastifyInstance, FastifyReply } from 'fastify';
import { z } from 'zod';
import { principalOf, requireScope } from '../auth.js';
import type { AppContext } from '../context.js';
import { parseBody } from '../http.js';

/**
 * 手机派机器人任务（契约 I4 + X3 robot-*，决策 D8）：
 *
 * - GET  /api/v1/robot/status  状态、电量、正在做的事（MCP status；不含位姿、地图、图像——D14）
 * - POST /api/v1/robot/plan    预演：{instruction, context?} → {plan_id, steps, summary, expires_at}（MCP run_task dry_run）
 * - POST /api/v1/robot/run     执行：{plan_id, pending_id}。plan_id 必须是这里预演过、同一成员、未过期、未用过的；
 *                              pending_id 是手机「待确认」卡的 id（主人点了同意才会来），记进审计
 * - POST /api/v1/robot/stop    立即停下（不需要确认）
 *
 * 「不确认就不执行」三层：手机（只有确认卡同意才调 run）、这里（plan_id + pending_id）、MCP 服务（只认自己预演的 plan_id）。
 * 机器人或技能连不上：503 + {code: robot_unreachable, message: 人话}，手机照实告诉主人。
 */
const PLAN_TTL_MS = 10 * 60_000;

const planBody = z.object({ instruction: z.string().min(1).max(200), context: z.string().max(500).optional() }).strict();
const runBody = z.object({ plan_id: z.string().regex(/^p-[0-9a-f]{6,32}$/), pending_id: z.string().min(1).max(80) }).strict();

interface Plan {
  memberId: string;
  instruction: string;
  expires: number;
}

export function registerRobotRoutes(app: FastifyInstance, ctx: AppContext): void {
  const auth = requireScope(ctx.store, 'api');
  const plans = new Map<string, Plan>();

  const unavailable = (reply: FastifyReply) =>
    reply.code(503).send({ code: 'robot_unreachable', message: '家里还没有接入机器人，或者机器人服务没开' });

  const call = async (reply: FastifyReply, tool: string, args: Record<string, unknown>) => {
    if (!ctx.robot?.available()) return { sent: unavailable(reply) };
    let r: { isError: boolean; text: string };
    try {
      r = await ctx.robot.call(tool, args);
    } catch (err) {
      ctx.logger.warn({ err, tool }, '机器人技能调用失败');
      return { sent: reply.code(503).send({ code: 'robot_unreachable', message: '家里的机器人现在连不上，可能没开机或不在家里网络里' }) };
    }
    let data: Record<string, unknown>;
    try {
      data = JSON.parse(r.text) as Record<string, unknown>;
    } catch {
      return { sent: reply.code(502).send({ code: 'fault', message: '机器人返回的内容看不懂' }) };
    }
    if (r.isError) {
      const code = String(data['code'] ?? 'fault');
      const status = code === 'robot_unreachable' ? 503 : code === 'unauthorized' ? 502 : code === 'busy' ? 409 : 400;
      if (code === 'unauthorized') ctx.logger.error({ tool }, '机器人令牌不对（EMB_ROBOT_TOKEN）');
      return { sent: reply.code(status).send({ code, message: String(data['message'] ?? '机器人没办成') }) };
    }
    return { data };
  };

  const audit = (req: Parameters<typeof principalOf>[0], action: string, decision: 'ok' | 'denied' | 'error', detail: Record<string, unknown>) => {
    const p = principalOf(req);
    ctx.store.audit.write({ householdId: p.householdId, memberId: p.memberId, actor: `member:${p.memberId}`, action, decision, detail });
  };

  app.get('/api/v1/robot/status', { preHandler: auth }, async (req, reply) => {
    const taskId = (req.query as Record<string, unknown> | undefined)?.['task_id'];
    const r = await call(reply, 'status', typeof taskId === 'string' && /^[A-Za-z0-9-]{4,64}$/.test(taskId) ? { task_id: taskId } : {});
    return r.sent ?? r.data;
  });

  app.post('/api/v1/robot/plan', { preHandler: auth }, async (req, reply) => {
    const body = parseBody(planBody, req.body);
    const r = await call(reply, 'run_task', { instruction: body.instruction, dry_run: true, ...(body.context ? { context: body.context } : {}) });
    if (r.sent) return r.sent;
    const planId = String(r.data['plan_id'] ?? '');
    const now = Date.now();
    for (const [k, v] of plans) if (v.expires < now) plans.delete(k);
    plans.set(planId, { memberId: principalOf(req).memberId, instruction: String(r.data['instruction'] ?? body.instruction), expires: now + PLAN_TTL_MS });
    audit(req, 'robot.plan', 'ok', { plan: planId, steps: Array.isArray(r.data['steps']) ? r.data['steps'].length : 0 });
    return r.data;
  });

  app.post('/api/v1/robot/run', { preHandler: auth }, async (req, reply) => {
    const body = parseBody(runBody, req.body);
    const p = principalOf(req);
    const plan = plans.get(body.plan_id);
    if (!plan || plan.memberId !== p.memberId) {
      audit(req, 'robot.run', 'denied', { plan: body.plan_id, reason: 'plan_required' });
      throw new HearthError('plan_required', '要先预演、主人确认后才能执行（这个计划不存在或已经执行过）', 400);
    }
    plans.delete(body.plan_id);
    if (plan.expires < Date.now()) {
      audit(req, 'robot.run', 'denied', { plan: body.plan_id, reason: 'plan_expired' });
      throw new HearthError('plan_expired', '确认等太久了，计划已过期，请再说一次', 400);
    }
    const r = await call(reply, 'run_task', { instruction: plan.instruction, dry_run: false, plan_id: body.plan_id });
    audit(req, 'robot.run', r.sent ? 'error' : 'ok', { plan: body.plan_id, confirmedVia: `phone-pending:${body.pending_id}`, task: r.data?.['task_id'] });
    return r.sent ?? r.data;
  });

  app.post('/api/v1/robot/stop', { preHandler: auth }, async (req, reply) => {
    const r = await call(reply, 'stop', {});
    audit(req, 'robot.stop', r.sent ? 'error' : 'ok', r.data ? { method: r.data['method'], elapsedMs: r.data['elapsed_ms'] } : {});
    return r.sent ?? r.data;
  });
}
