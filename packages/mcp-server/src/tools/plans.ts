import { formatLocal, fromLocalParts, toLocalParts } from '@hearth/core';
import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import type { Plan } from '@hearth/store';
import { TOTAL_BUDGET } from '@hearth/store';
import { z } from 'zod';
import { defineTool } from '../tool.js';
import type { ToolContext } from '../tool.js';

/*
 * 计划与预算（docs/BENCHMARK_MUSE.md M1、M4）。
 */

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });
const actorOf = (ctx: ToolContext) =>
  ctx.engineId ? `engine:${ctx.engineId}` : `member:${ctx.memberId}`;
const planId = z
  .string()
  .regex(/^pln_[a-f0-9]{32}$/)
  .describe('计划 ID，形如 pln_xxx（先用 plan_list 查）');
const dateSchema = z
  .string()
  .regex(/^\d{4}-\d{2}-\d{2}$/)
  .describe('本地日期 YYYY-MM-DD');

export function describePlan(p: Plan): string {
  const done = p.milestones.filter((m) => m.done).length;
  const ms = p.milestones
    .map(
      (m, i) => `  ${i}. ${m.done ? '✓' : '○'} ${m.title}${m.due ? `（${m.due.slice(5)}）` : ''}`,
    )
    .join('\n');
  const last = p.progress.at(-1);
  return [
    `[${p.id}] ${p.title}（${done}/${p.milestones.length}${p.status !== 'active' ? ` · ${p.status === 'done' ? '已完成' : p.status === 'paused' ? '暂停' : '放弃'}` : ''}）${p.goalId ? ` 目标 ${p.goalId}` : ''}`,
    p.why ? `  为什么：${p.why}` : '',
    ms,
    p.next ? `  下一步：${p.next}` : '',
    last ? `  最近进展：${last.at.slice(5, 10)} ${last.note}` : '',
  ]
    .filter(Boolean)
    .join('\n');
}

export const planCreate = defineTool({
  name: 'plan_create',
  title: '做一个计划',
  description:
    '主人说出一个需要一段时间才能达成的结果时（“今年存下 5 万”“孩子期末数学到 90”“三个月瘦 5 斤”“年底前换一台车”），' +
    '做一个计划：拆成 3~8 个可检查的里程碑（有日期更好），写下第一步。之后你会在每次工作时看到它、按它推进。' +
    '一件几天内就能办完的事用 matter_create，不要做成计划。',
  domain: 'plan',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    title: z.string().min(2).max(60).describe('要达成的结果，例如“今年存下 5 万”'),
    why: z.string().max(200).optional().describe('为什么要做（主人的原话最好）'),
    goal: z.string().max(80).optional().describe('关联的家庭目标 ID'),
    milestones: z
      .array(z.object({ title: z.string().min(2).max(60), due: dateSchema.optional() }).strict())
      .min(1)
      .max(8)
      .describe('里程碑：可检查的阶段结果，例如 {title:"3 月底存到 1.2 万", due:"2026-03-31"}'),
    next: z.string().max(120).optional().describe('你接下来要做的第一步'),
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    const p = ctx.store.plans.create(scope, {
      title: args.title,
      why: args.why,
      goalId: args.goal,
      milestones: args.milestones.map((m) => ({ title: m.title, due: m.due ?? null })),
      next: args.next,
    });
    ctx.store.journal.add(scope, {
      at: ctx.now(),
      actor: actorOf(ctx),
      kind: 'goal.progress',
      summary: `做了计划：${p.title}（${p.milestones.length} 个里程碑）`,
      goalId: args.goal,
    });
    return {
      text: `已做好计划：\n${describePlan(p)}`,
      data: p,
      card: {
        kind: 'goal',
        title: p.title,
        subtitle: `${p.milestones.length} 个里程碑${args.next ? ` · 下一步：${args.next}` : ''}`,
      },
    };
  },
});

export const planUpdate = defineTool({
  name: 'plan_update',
  title: '推进计划',
  description:
    '推进一个计划：勾选完成的里程碑（按序号，从 0 开始）、追加里程碑、写一条进展、更新下一步、暂停 / 完成 / 放弃。' +
    '有新情况和计划相关时（存款到账、成绩出来、体重记录）就写一条进展。',
  domain: 'plan',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: planId,
    complete: z
      .array(z.number().int().min(0).max(11))
      .max(12)
      .optional()
      .describe('完成的里程碑序号'),
    reopen: z
      .array(z.number().int().min(0).max(11))
      .max(12)
      .optional()
      .describe('重新打开的里程碑序号'),
    add: z
      .array(z.object({ title: z.string().min(2).max(60), due: dateSchema.optional() }).strict())
      .max(4)
      .optional()
      .describe('追加的里程碑'),
    progress: z
      .string()
      .max(200)
      .optional()
      .describe('一句话进展，例如“9 月存了 4200，累计 3.1 万”'),
    next: z.string().max(120).optional().describe('新的下一步'),
    status: z.enum(['active', 'paused', 'done', 'dropped']).optional(),
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    const r = ctx.store.plans.update(scope, args.id, {
      complete: args.complete,
      reopen: args.reopen,
      addMilestones: args.add?.map((m) => ({ title: m.title, due: m.due ?? null })),
      progress: args.progress,
      next: args.next,
      status: args.status,
    });
    if (!r) return { text: `没有找到计划 ${args.id}。` };
    for (const m of r.completed) {
      ctx.store.journal.add(scope, {
        at: ctx.now(),
        actor: actorOf(ctx),
        kind: 'goal.progress',
        summary: `${r.plan.title}：完成里程碑「${m.title}」`,
        goalId: r.plan.goalId,
      });
    }
    if (args.progress) {
      ctx.store.journal.add(scope, {
        at: ctx.now(),
        actor: actorOf(ctx),
        kind: 'goal.progress',
        summary: `${r.plan.title}：${args.progress}`,
        goalId: r.plan.goalId,
      });
    }
    return {
      text: `${r.plan.status === 'done' ? '计划全部完成！\n' : ''}${describePlan(r.plan)}`,
      data: r.plan,
      ...(r.completed.length
        ? {
            card: {
              kind: 'goal' as const,
              title: `完成：${r.completed.map((m) => m.title).join('、')}`,
              subtitle: r.plan.title,
            },
          }
        : {}),
    };
  },
});

export const planList = defineTool({
  name: 'plan_list',
  title: '查看计划',
  description: '查看进行中的计划、里程碑与进展。主人问“存钱计划怎么样了”“我们在推进哪些事”时调用。',
  domain: 'plan',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    status: z
      .enum(['active', 'paused', 'done', 'dropped', 'all'])
      .optional()
      .describe('默认 active'),
  },
  run(args, ctx) {
    const list = ctx.store.plans.list(scopeOf(ctx), args.status ?? 'active');
    if (list.length === 0)
      return {
        text: `${PRIVATE_DATA_MARKER}\n没有${args.status === 'all' ? '' : '进行中的'}计划。`,
      };
    return { text: `${PRIVATE_DATA_MARKER}\n${list.map(describePlan).join('\n\n')}`, data: list };
  },
});

// ---------------------------------------------------------------------------
// 预算（M4）
// ---------------------------------------------------------------------------

/** 本月（家庭时区）的起止。 */
function monthRange(
  now: Date,
  tz: string,
): { start: Date; end: Date; dayOfMonth: number; daysInMonth: number } {
  const p = toLocalParts(now, tz);
  const start = fromLocalParts(
    { year: p.year, month: p.month, day: 1, hour: 0, minute: 0, second: 0 },
    tz,
  );
  const end = fromLocalParts(
    { year: p.year, month: p.month + 1, day: 1, hour: 0, minute: 0, second: 0 },
    tz,
  );
  const daysInMonth = Math.round((end.getTime() - start.getTime()) / 86_400_000);
  return { start, end, dayOfMonth: p.day, daysInMonth };
}

const yuan = (n: number) => `¥${Math.round(n).toLocaleString('zh-CN')}`;

export const budgetSet = defineTool({
  name: 'budget_set',
  title: '设预算',
  description:
    '设置或取消每月预算：某个类别（例如“餐饮”“外卖”“购物”），或总预算（category 填“总”）。' +
    '主人说“外卖每月控制在 800”“这个月总共别超过 1 万”时调用。amount 为 0 表示取消。',
  domain: 'finance',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    category: z.string().min(1).max(20).describe('类别名，与记账分类一致；总预算填“总”'),
    amount: z.number().min(0).max(10_000_000).describe('每月金额（元）；0 表示取消'),
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    const cat =
      args.category === '总' || args.category === '总预算' ? TOTAL_BUDGET : args.category.trim();
    const label = cat === TOTAL_BUDGET ? '总预算' : `${cat}预算`;
    if (args.amount === 0) {
      ctx.store.budgets.remove(scope, cat);
      return { text: `已取消${label}。` };
    }
    ctx.store.budgets.set(scope, cat, Math.round(args.amount * 100) / 100);
    return {
      text: `已设好${label}：每月 ${yuan(args.amount)}。超出前会提醒。`,
      card: { kind: 'goal', title: `${label} ${yuan(args.amount)}/月`, subtitle: '超出前会提醒你' },
    };
  },
});

export const budgetStatus = defineTool({
  name: 'budget_status',
  title: '看预算进度',
  description:
    '本月各项预算用了多少、按目前速度月底会不会超。主人问“这个月还能花多少”“外卖超了没”时调用。',
  domain: 'finance',
  risk: 'read',
  external: false,
  reversible: true,
  input: {},
  run(_args, ctx) {
    const scope = scopeOf(ctx);
    const budgets = ctx.store.budgets.list(scope);
    if (budgets.length === 0) return { text: '还没有设预算。可以说“外卖每月控制在 800”。' };
    // 优先用管家服务的算法（与支出页、预算提醒一致）
    const shared = ctx.butler?.budgetStatus?.(scope);
    if (shared) {
      const lines = shared.map((b) => {
        const label = b.category === TOTAL_BUDGET ? '总预算' : b.category;
        const warn =
          b.state === 'over'
            ? '，已超出'
            : b.state === 'warning'
              ? `，照这个速度月底约 ${yuan(b.forecast)}`
              : '';
        return `- ${label}：${yuan(b.spent)} / ${yuan(b.monthlyAmount)}（${Math.round((b.spent / b.monthlyAmount) * 100)}%）${warn}`;
      });
      return { text: `${PRIVATE_DATA_MARKER}\n本月预算：\n${lines.join('\n')}`, data: shared };
    }
    const { start, end, dayOfMonth, daysInMonth } = monthRange(ctx.now(), ctx.timezone);
    const s = ctx.store.finance.summary(scope, start, end);
    const lines = budgets.map((b) => {
      const spent =
        b.category === TOTAL_BUDGET
          ? s.totalOut
          : (s.byCategory.find((c) => c.category === b.category)?.amount ?? 0);
      const projected = (spent / Math.max(1, dayOfMonth)) * daysInMonth;
      const label = b.category === TOTAL_BUDGET ? '总预算' : b.category;
      const pct = Math.round((spent / b.monthlyAmount) * 100);
      const warn =
        spent > b.monthlyAmount
          ? '，已超出'
          : projected > b.monthlyAmount
            ? `，照这个速度月底约 ${yuan(projected)}，会超`
            : '';
      return `- ${label}：${yuan(spent)} / ${yuan(b.monthlyAmount)}（${pct}%）${warn}`;
    });
    return {
      text: `${PRIVATE_DATA_MARKER}\n本月（第 ${dayOfMonth}/${daysInMonth} 天）：\n${lines.join('\n')}`,
      data: { budgets, month: formatLocal(start, ctx.timezone).slice(0, 7) },
    };
  },
});
