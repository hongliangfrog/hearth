import { formatLocal, localDayRange, parseUserTime } from '@hearth/core';
import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import type { Matter, MatterLedgerPatch } from '@hearth/store';
import { z } from 'zod';
import { findMember } from './reminder.js';
import { defineTool } from '../tool.js';
import type { ToolContext } from '../tool.js';

/*
 * 管家工具（docs/BUTLER_UPGRADE.md 3.1）：让智能体“有手”——能看简报、读写事务、查账、看目标、记录目标进展。
 * 工具只依赖 ToolContext.butler 这个窄接口（启动时注入），不直接依赖主动引擎或目标系统的实现。
 * 所有返回都带私有数据标记：模型网关据此强制走家庭信任区。
 */

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });
const actorOf = (ctx: ToolContext) =>
  ctx.engineId ? `engine:${ctx.engineId}` : `member:${ctx.memberId}`;
const yuan = (n: number) =>
  `¥${n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;

function describeMatter(m: Matter, tz: string): string {
  const due = m.dueAt ? ` · 期限 ${formatLocal(new Date(m.dueAt), tz).slice(0, 16)}` : '';
  const status = m.status === 'open' ? '' : m.status === 'done' ? '（已完成）' : '（已忽略）';
  const steps = stepsOf(m);
  const progress = steps.length
    ? ` · 步骤 ${steps.filter((s) => s.done).length}/${steps.length}：${steps.map((s, i) => `${i + 1}.${s.done ? '✓' : ''}${s.title}`).join(' ')}`
    : '';
  return `[${m.id}] ${m.title}${m.detail ? ` —— ${m.detail}` : ''}${due}${progress}${status}`;
}

function butlerOf(ctx: ToolContext) {
  if (!ctx.butler) throw new Error('管家服务未启用');
  return ctx.butler;
}

const matterId = z
  .string()
  .regex(/^mat_[a-f0-9]{32}$/)
  .describe('事务 ID，形如 mat_xxx（先用 matter_list 查）');

export const butlerBriefing = defineTool({
  name: 'butler_briefing',
  title: '查看管家简报',
  description:
    '查看这个家当前的情况：进行中的事（快递、账单、行程、预约、待办）及紧急程度、本周支出、昨天管家做了什么、重点目标。' +
    '用户问“最近有什么事”“今天要做什么”“这周怎么样”时先调用它。',
  domain: 'butler',
  risk: 'read',
  external: false,
  reversible: true,
  input: {},
  run(_args, ctx) {
    const b = butlerOf(ctx).briefing(scopeOf(ctx));
    const lines = [PRIVATE_DATA_MARKER, b.headline];
    for (const i of b.items)
      lines.push(
        `- ${i.title}${i.detail ? `（${i.detail}）` : ''}${i.why ? ` · ${i.why}` : ''}${i.urgent ? ' · 紧急' : ''}`,
      );
    if (b.spending)
      lines.push(
        `本周支出 ${yuan(b.spending.weekOut)}${b.spending.topCategory ? `，${b.spending.topCategory}最多` : ''}；本月 ${yuan(b.spending.monthOut)}`,
      );
    if (b.yesterday) lines.push(b.yesterday.summary);
    const focus = butlerOf(ctx).focusGoals();
    if (focus.length) lines.push(`重点目标：${focus.map((g) => g.title).join('；')}`);
    return { text: lines.join('\n'), data: b };
  },
});

export const matterList = defineTool({
  name: 'matter_list',
  title: '查看事务',
  description: '列出管家在跟进的事务。默认只看进行中的。',
  domain: 'butler',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    status: z
      .enum(['open', 'done', 'all'])
      .optional()
      .describe('open 进行中（默认）；done 已完成；all 全部'),
    kind: z
      .enum(['parcel', 'bill', 'trip', 'appointment', 'todo'])
      .optional()
      .describe('类型：parcel 快递，bill 账单，trip 行程，appointment 预约，todo 待办'),
  },
  run(args, ctx) {
    const list = ctx.store.matters.list(scopeOf(ctx), {
      status: args.status ?? 'open',
      kind: args.kind,
      limit: 50,
    });
    if (list.length === 0)
      return { text: `${PRIVATE_DATA_MARKER}\n没有符合条件的事务。`, data: [] };
    return {
      text: `${PRIVATE_DATA_MARKER}\n共 ${list.length} 件：\n${list.map((m) => `- ${describeMatter(m, ctx.timezone)}`).join('\n')}`,
      data: list,
    };
  },
});

export const matterCreate = defineTool({
  name: 'matter_create',
  title: '交给管家跟进',
  description:
    '把一件需要跟进到办完的事交给管家：用户说“下周三之前要交研学费”“月底前续保”“记得给妈妈买药”时调用。' +
    '与 reminder_create 的区别：提醒只在某个时刻响一次；事务会出现在今天页，由管家按期限主动跟进，直到标记完成。' +
    '有明确截止时间的，请填写 due。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    title: z.string().min(2).max(60).describe('这件事，简短明确，例如“交研学费”'),
    detail: z.string().max(300).optional().describe('补充信息，例如金额、地点、需要的材料'),
    due: z
      .string()
      .min(8)
      .max(40)
      .optional()
      .describe('截止时间，家庭时区的本地时间 "YYYY-MM-DD HH:mm"；只有日期时默认当天 20:00'),
    goal: z.string().max(80).optional().describe('关联的家庭目标 ID（可选，见 goals_overview）'),
    steps: z
      .array(z.string().min(2).max(40))
      .max(6)
      .optional()
      .describe(
        '需要几步才能办完时，拆成 2~6 个具体步骤（动词开头），例如 ["网上预约","准备疫苗本","出发前提醒"]。一步就能办完的不填',
      ),
  },
  run(args, ctx) {
    const due = args.due
      ? parseUserTime(
          /^\d{4}-\d{2}-\d{2}$/.test(args.due.trim()) ? `${args.due.trim()} 20:00` : args.due,
          ctx.timezone,
        )
      : null;
    const scope = scopeOf(ctx);
    const { matter, created } = ctx.store.matters.upsert(scope, {
      kind: 'todo',
      title: args.title,
      detail: args.detail ?? null,
      dueAt: due?.toISOString() ?? null,
      fields: {
        createdBy: actorOf(ctx),
        ...(args.steps?.length
          ? { steps: args.steps.map((title) => ({ title, done: false })) }
          : {}),
      },
      dedupeKey: `todo:agent:${args.title}:${due?.toISOString().slice(0, 10) ?? ''}`,
      source: ctx.engineId ? 'engine' : 'member',
      // 有截止的交代事项同时进入截止兜底；有步骤的把第一步写进“下一步”
      ledger: {
        ...(due ? { deadlineAt: due.toISOString() } : {}),
        ...(args.steps?.length ? { nextAction: args.steps[0] } : {}),
      },
    });
    if (args.goal) ctx.store.matterGoals.link(matter.id, [args.goal]);
    let logId: string | undefined;
    if (created) {
      logId = ctx.store.journal.add(scope, {
        at: ctx.now(),
        actor: actorOf(ctx),
        kind: 'matter.created',
        summary: `接下：${matter.title}${due ? `（${formatLocal(due, ctx.timezone).slice(5, 16)} 前）` : ''}`,
        matterId: matter.id,
        goalId: args.goal,
        undo: { type: 'matter_create', matterId: matter.id },
      }).id;
    }
    butlerOf(ctx).onMatterChanged(scope, matter);
    const steps = stepsOf(matter);
    return {
      text: created
        ? `已交给管家跟进：${describeMatter(matter, ctx.timezone)}。它会出现在今天页，并在期限前提醒。` +
          (steps.length ? `\n步骤：${steps.map((s, i) => `${i + 1}. ${s.title}`).join('；')}` : '')
        : `这件事已经在跟进了：${describeMatter(matter, ctx.timezone)}`,
      data: matter,
      card: {
        kind: 'matter',
        title: matter.title,
        subtitle:
          [
            due ? `${formatLocal(due, ctx.timezone).slice(5, 16)} 前` : '',
            steps.length ? `${steps.length} 步` : '',
          ]
            .filter(Boolean)
            .join(' · ') || '管家会跟进到办完',
        undo: logId,
      },
    };
  },
});

export interface MatterStep {
  title: string;
  done: boolean;
}

/** 事务的步骤清单（fields.steps），格式不对时视为没有。 */
export function stepsOf(m: Matter): MatterStep[] {
  const raw = m.fields['steps'];
  if (!Array.isArray(raw)) return [];
  return raw
    .filter(
      (s): s is MatterStep =>
        typeof s === 'object' && s !== null && typeof (s as MatterStep).title === 'string',
    )
    .map((s) => ({ title: s.title, done: s.done === true }));
}

export const matterStep = defineTool({
  name: 'matter_step',
  title: '推进事务步骤',
  description:
    '勾选或取消事务的某一步（步骤由 matter_create 的 steps 创建），也可以追加一步；顺带更新“下一步”。' +
    '用户说“疫苗已经约好了”时，找到对应事务把“预约”这一步勾上，并用 next 说明接下来做什么。全部勾完时事务自动完成。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: matterId,
    step: z.number().int().min(1).max(10).optional().describe('第几步（从 1 开始）'),
    done: z.boolean().optional().describe('true 勾上（默认），false 取消'),
    add: z.string().min(2).max(40).optional().describe('追加的新步骤'),
    next: z.string().max(60).optional().describe('下一步做什么（一句话），例如“等保险公司报价”'),
    nextAt: z
      .string()
      .min(8)
      .max(40)
      .optional()
      .describe('下一步什么时候做（本地时间 "YYYY-MM-DD HH:mm"）'),
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    const m = ctx.store.matters.get(scope, args.id);
    if (!m) return { text: `没有找到事务 ${args.id}。` };
    const steps = stepsOf(m);
    if (args.add) steps.push({ title: args.add, done: false });
    if (args.step !== undefined) {
      const s = steps[args.step - 1];
      if (!s) return { text: `这件事只有 ${steps.length} 步。` };
      s.done = args.done ?? true;
    }
    const next = applySteps(ctx, m, steps);
    if (next.status !== 'open') return { text: `全部步骤完成，已结案：${next.title}`, data: next };
    if (args.next !== undefined || args.nextAt !== undefined) {
      const nextAt = args.nextAt ? parseUserTime(args.nextAt, ctx.timezone).toISOString() : null;
      advanceLedger(
        ctx,
        next,
        { nextAction: args.next ?? null, nextAt },
        {
          kind: 'step',
          summary: args.next ? `下一步：${args.next}` : '更新了下一步时间',
        },
        `推进：${next.title}${args.next ? `，下一步 ${args.next}` : ''}`,
      );
    }
    const left = steps.filter((s) => !s.done);
    return {
      text: `已更新步骤（还剩 ${left.length} 步${left[0] ? `，下一步：${left[0].title}` : ''}）`,
      data: next,
    };
  },
});

/**
 * 推进账本（docs/TAKEOVER.md 3.1、B3）：修改账本字段、记事务进展、写管家日志（可撤销）。
 * 所有推进类工具（交接 / 等外部 / 要决定 / 下一步）共用，保证每次推进都有“谁、做了什么、依据”。
 */
function advanceLedger(
  ctx: ToolContext,
  m: Matter,
  patch: MatterLedgerPatch,
  event: { kind: string; summary: string; data?: Record<string, unknown> },
  summary: string,
): Matter {
  const scope = scopeOf(ctx);
  // 撤销信息：推进前的账本值
  const before: Record<string, string | null> = {};
  for (const key of Object.keys(patch) as Array<keyof MatterLedgerPatch>) {
    if (patch[key] === undefined) continue;
    before[key] = (m[key] as string | null) ?? null;
  }
  const next = ctx.store.matters.patchLedger(scope, m.id, patch) ?? m;
  ctx.store.matters.addEvent(scope, m.id, {
    actor: actorOf(ctx),
    kind: event.kind,
    summary: event.summary,
    data: event.data,
  });
  ctx.store.journal.add(scope, {
    at: ctx.now(),
    actor: actorOf(ctx),
    kind: 'matter.progress',
    summary,
    matterId: m.id,
    undo: { type: 'matter_ledger', matterId: m.id, before },
  });
  butlerOf(ctx).onMatterChanged(scope, next);
  return next;
}

/** 归一化交接对象：'管家' / 'steward' → steward；'我' / 自己的称呼 → null（主人本人）；家人 → 成员 ID。 */
function resolveAssignee(
  ctx: ToolContext,
  to: string,
): { id: string | null; label: string } | { error: string } {
  const name = to.trim();
  if (/^(管家|steward|你来|你来办)$/i.test(name)) return { id: 'steward', label: '管家' };
  if (/^(我|我自己|主人|me)$/i.test(name)) return { id: null, label: '你' };
  const members = ctx.store.households.listMembers(ctx.householdId);
  const target = findMember(members, name);
  if (!target)
    return {
      error: `家里没有叫“${name}”的成员。现有成员：${members.map((m) => m.name).join('、') || '（还没有添加家人）'}。交给管家或你自己不需要填家人。`,
    };
  if (target.id === ctx.memberId) return { id: null, label: '你' };
  return { id: target.id, label: target.name };
}

export const matterHandoff = defineTool({
  name: 'matter_handoff',
  title: '交接事务',
  description:
    '改变一件事由谁在办：交给管家自动跟进、交还给你、或者派给家人。' +
    '用户说“这件事交给你了”“这事我自己来”“让老婆去办”时调用。交接后事务出现在今天页对应区块。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: matterId,
    to: z
      .string()
      .min(1)
      .max(20)
      .describe('交给谁：“管家”（自动跟进）、“我”（交还主人），或家人的称呼'),
    note: z.string().max(200).optional().describe('交接说明：接下来要做什么，一句话'),
  },
  preview(args, ctx) {
    const target = resolveAssignee(ctx, args.to);
    const label = 'error' in target ? args.to : target.label;
    return `把「${ctx.store.matters.get(scopeOf(ctx), args.id)?.title ?? args.id}」交给${label}${args.note ? `：${args.note}` : ''}`;
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    const m = ctx.store.matters.get(scope, args.id);
    if (!m) return { text: `没有找到事务 ${args.id}。` };
    const target = resolveAssignee(ctx, args.to);
    if ('error' in target) return { text: target.error };
    const next = advanceLedger(
      ctx,
      m,
      {
        assignee: target.id,
        phase: 'active',
        waitingOn: null,
        nextAction: args.note ?? null,
      },
      { kind: 'handoff', summary: `交接给${target.label}${args.note ? `：${args.note}` : ''}` },
      `交接：${m.title} → ${target.label}${args.note ? `（${args.note}）` : ''}`,
    );
    return {
      text: `已把「${next.title}」交给${target.label}跟进${args.note ? `：${args.note}` : ''}。${
        target.id === 'steward' ? '管家会按下一步主动推进，需要你决定时再找你。' : ''
      }`,
      data: next,
      card: { kind: 'matter', title: next.title, subtitle: `交给${target.label}跟进` },
    };
  },
});

export const matterWait = defineTool({
  name: 'matter_wait',
  title: '标记等外部',
  description:
    '一件事卡在外部（对方没回复、材料在审核），标记后暂停推进，并安排到点催办。' +
    '管家交完材料等报价、等老师回复时调用。到催办时间会出现在今天页并推送。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: matterId,
    on: z.string().min(1).max(40).describe('卡在谁那里，例如“保险公司报价”“老师回复”“审核”'),
    days: z.number().int().min(1).max(30).optional().describe('过多少天没回音就催办，默认 3 天'),
    note: z.string().max(200).optional().describe('催办时要说什么，例如“问报价出了没有”'),
  },
  preview(args, ctx) {
    const days = args.days ?? 3;
    const at = new Date(ctx.now().getTime() + days * 86_400_000);
    return `「${ctx.store.matters.get(scopeOf(ctx), args.id)?.title ?? args.id}」标记等${args.on}，${formatLocal(at, ctx.timezone).slice(5, 16)} 没回音就催办`;
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    const m = ctx.store.matters.get(scope, args.id);
    if (!m) return { text: `没有找到事务 ${args.id}。` };
    const days = args.days ?? 3;
    const nudgeAt = new Date(ctx.now().getTime() + days * 86_400_000);
    const nextAction = args.note ? `催办 ${args.on}：${args.note}` : `催办：${args.on}`;
    const next = advanceLedger(
      ctx,
      m,
      {
        phase: 'waiting',
        waitingOn: args.on,
        nextAt: nudgeAt.toISOString(),
        nextAction,
      },
      { kind: 'waiting', summary: `等外部：${args.on}，${days} 天后催办` },
      `等外部：${m.title}（${args.on}），${formatLocal(nudgeAt, ctx.timezone).slice(5, 16)} 催办`,
    );
    return {
      text: `已标记「${next.title}」等${args.on}。${formatLocal(nudgeAt, ctx.timezone).slice(5, 16)} 没回音会提醒你催办${args.note ? `：${args.note}` : ''}。期间它出现在“管家在办”，不打扰你。`,
      data: next,
    };
  },
});

export const matterDecide = defineTool({
  name: 'matter_decide',
  title: '请你决定',
  description:
    '一件事到了必须由主人拍板的地方，把决定交给你：问题、选项、管家建议。' +
    '会出现在今天页“等你决定”并推送。选完之后用 matter_step 或 matter_handoff 继续推进。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: matterId,
    question: z.string().min(2).max(200).describe('要你决定的问题，一句话，例如“续哪家保险？”'),
    options: z
      .array(z.string().min(1).max(40))
      .min(2)
      .max(4)
      .describe('2~4 个选项，每个不超过 10 个字'),
    suggest: z.string().max(200).optional().describe('管家的建议和理由'),
    deadline: z
      .string()
      .min(8)
      .max(40)
      .optional()
      .describe('最晚什么时候要决定（本地时间 "YYYY-MM-DD HH:mm"）'),
  },
  preview(args, ctx) {
    return `就「${ctx.store.matters.get(scopeOf(ctx), args.id)?.title ?? args.id}」问你：${args.question}（${args.options.join(' / ')}）`;
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    const m = ctx.store.matters.get(scope, args.id);
    if (!m) return { text: `没有找到事务 ${args.id}。` };
    const deadlineAt = args.deadline
      ? parseUserTime(args.deadline, ctx.timezone).toISOString()
      : null;
    const next = advanceLedger(
      ctx,
      m,
      { phase: 'decide', nextAction: `等你决定：${args.question}`, nextAt: deadlineAt },
      {
        kind: 'decide',
        summary: `要你决定：${args.question}`,
        data: { question: args.question, options: args.options, suggest: args.suggest ?? null },
      },
      `要你决定：${m.title} —— ${args.question}`,
    );
    // 同一个问题不要反复推送；选项或问题变了才再推一次
    const previous = next.fields['decision'] as { question?: string } | undefined;
    if (!previous || previous.question !== args.question) {
      ctx.store.nudges.create(scope, {
        matterId: m.id,
        category: 'matter.decide',
        tier: 'now',
        title: `要你决定：${m.title}`,
        body: [args.question, args.suggest ? `建议：${args.suggest}` : null]
          .filter(Boolean)
          .join('\n'),
        actions: args.options.map((option) => ({ type: 'decide', label: option, option })),
        notBefore: ctx.now(),
        expiresAt: deadlineAt
          ? new Date(new Date(deadlineAt).getTime() + 3 * 86_400_000)
          : undefined,
        attempt: 0,
      });
    }
    const withDecision = {
      ...next,
      fields: {
        ...next.fields,
        decision: {
          question: args.question,
          options: args.options,
          suggest: args.suggest ?? null,
          askedAt: ctx.now().toISOString(),
          by: actorOf(ctx),
        },
      },
    };
    ctx.store.db
      .prepare('UPDATE matter SET fields_json = ? WHERE id = ?')
      .run(JSON.stringify(withDecision.fields), m.id);
    return {
      text: `已把决定交给你：${args.question}\n选项：${args.options.join(' / ')}${args.suggest ? `\n管家建议：${args.suggest}` : ''}。会出现在今天页“等你决定”。`,
      data: withDecision,
      card: {
        kind: 'matter',
        title: args.question,
        subtitle: args.options.join(' / '),
      },
    };
  },
});

/** 写回步骤；全部完成时结案并记日志。供工具与 REST 接口共用。 */
export function applySteps(ctx: ToolContext, m: Matter, steps: MatterStep[]): Matter {
  const scope = scopeOf(ctx);
  ctx.store.db
    .prepare('UPDATE matter SET fields_json = ?, updated_at = ? WHERE id = ?')
    .run(JSON.stringify({ ...m.fields, steps }), ctx.now().toISOString(), m.id);
  let next = ctx.store.matters.get(scope, m.id) ?? m;
  if (steps.length > 0 && steps.every((s) => s.done) && next.status === 'open') {
    next = ctx.store.matters.setStatus(scope, m.id, 'done') ?? next;
    ctx.store.journal.add(scope, {
      at: ctx.now(),
      actor: actorOf(ctx),
      kind: 'matter.closed',
      summary: `全部步骤完成：${next.title}`,
      matterId: next.id,
      undo: { type: 'matter_close', matterId: next.id },
    });
  }
  butlerOf(ctx).onMatterChanged(scope, next);
  return next;
}

export const matterUpdate = defineTool({
  name: 'matter_update',
  title: '更新事务',
  description: '标记事务已完成或不用管了，或者修改期限。用户说“研学费交了”“那个快递取了”时调用。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: matterId,
    status: z
      .enum(['open', 'done', 'dismissed'])
      .optional()
      .describe('done 已完成；dismissed 不用管了；open 重新打开'),
    due: z
      .string()
      .min(8)
      .max(40)
      .optional()
      .describe('新的截止时间（本地时间 "YYYY-MM-DD HH:mm"）'),
  },
  run(args, ctx) {
    const scope = scopeOf(ctx);
    let m = ctx.store.matters.get(scope, args.id);
    if (!m) return { text: `没有找到事务 ${args.id}。` };
    if (args.due) {
      const due = parseUserTime(args.due, ctx.timezone).toISOString();
      ctx.store.db
        .prepare('UPDATE matter SET due_at = ?, updated_at = ? WHERE id = ?')
        .run(due, ctx.now().toISOString(), m.id);
      m = ctx.store.matters.get(scope, m.id) ?? m;
    }
    if (args.status && args.status !== m.status) {
      m = ctx.store.matters.setStatus(scope, m.id, args.status) ?? m;
      if (args.status !== 'open') {
        ctx.store.journal.add(scope, {
          at: ctx.now(),
          actor: actorOf(ctx),
          kind: 'matter.closed',
          summary: `${args.status === 'done' ? '已完成' : '不再跟进'}：${m.title}`,
          matterId: m.id,
          undo: { type: 'matter_close', matterId: m.id },
        });
      }
    }
    butlerOf(ctx).onMatterChanged(scope, m);
    return { text: `已更新：${describeMatter(m, ctx.timezone)}`, data: m };
  },
});

export const financeQuery = defineTool({
  name: 'finance_query',
  title: '查账',
  description:
    '查询自动记账的数据：一段时间的总支出 / 收入、按类别汇总、最近流水，可按商户关键字过滤。' +
    '用户问“这周钱花哪了”“这个月外卖花了多少”“最近在京东买了什么”时调用。',
  domain: 'butler',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    days: z.number().int().min(1).max(366).optional().describe('最近多少天，默认 7'),
    merchant: z.string().max(40).optional().describe('商户关键字，只看匹配的流水'),
    category: z.string().max(20).optional().describe('类别，例如 餐饮、购物、交通'),
  },
  run(args, ctx) {
    const days = args.days ?? 7;
    const scope = scopeOf(ctx);
    const end = localDayRange(ctx.now(), ctx.timezone).end;
    const start = new Date(end.getTime() - days * 86_400_000);
    const s = ctx.store.finance.summary(scope, start, end);
    let txns = ctx.store.finance.list(scope, start, end, 200);
    if (args.merchant) txns = txns.filter((t) => t.merchant?.includes(args.merchant ?? ''));
    if (args.category) txns = txns.filter((t) => t.category === args.category);
    const lines = [
      PRIVATE_DATA_MARKER,
      `最近 ${days} 天：支出 ${yuan(s.totalOut)}，收入 ${yuan(s.totalIn)}`,
    ];
    if (!args.merchant && !args.category && s.byCategory.length)
      lines.push(
        `按类别：${s.byCategory.map((c) => `${c.category} ${yuan(c.amount)}（${c.count} 笔）`).join('；')}`,
      );
    if (args.merchant || args.category) {
      const total = txns.filter((t) => t.direction === 'out').reduce((sum, t) => sum + t.amount, 0);
      lines.push(`匹配 ${txns.length} 笔，合计支出 ${yuan(total)}`);
    }
    for (const t of txns.slice(0, 15))
      lines.push(
        `- ${formatLocal(new Date(t.occurredAt), ctx.timezone).slice(5, 16)} ${t.direction === 'out' ? '支出' : '收入'} ${yuan(t.amount)} ${t.merchant ?? ''} [${t.category}]`,
      );
    if (s.totalOut === 0 && s.totalIn === 0)
      lines.push('（这段时间没有记账数据。记账来自银行短信和支付通知）');
    return { text: lines.join('\n'), data: { summary: s, txns: txns.slice(0, 50) } };
  },
});

export const goalsOverview = defineTool({
  name: 'goals_overview',
  title: '查看家庭目标',
  description:
    '查看这个家的目标：重点目标（主动推进）、守望目标（留意异常），以及每个目标管家会做什么、近期进展。',
  domain: 'butler',
  risk: 'read',
  external: false,
  reversible: true,
  input: {},
  run(_args, ctx) {
    const goals = butlerOf(ctx).goals();
    const lines = [PRIVATE_DATA_MARKER];
    const since = new Date(ctx.now().getTime() - 30 * 86_400_000);
    for (const tier of ['focus', 'watch'] as const) {
      const list = goals.filter((g) => g.tier === tier);
      if (!list.length) continue;
      lines.push(tier === 'focus' ? '重点目标：' : '守望目标：');
      for (const g of list) {
        const last = ctx.store.journal.goalProgress(ctx.householdId, g.id, since, ctx.now())[0];
        lines.push(`- [${g.id}] ${g.title}${last ? ` · 最近进展：${last.summary}` : ''}`);
      }
    }
    return { text: lines.join('\n'), data: goals };
  },
});

export const goalLog = defineTool({
  name: 'goal_log',
  title: '记录目标进展',
  description:
    '记录某个家庭目标的一条进展或数据点，周报会汇总。例如“孩子这次数学单元测验 92 分”“这个月存下 3000 元”“今天跑了 5 公里”。' +
    '先用 goals_overview 找到目标 ID。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    goal: z.string().min(2).max(80).describe('目标 ID'),
    note: z.string().min(2).max(200).describe('这条进展，一句话'),
  },
  run(args, ctx) {
    const goal = butlerOf(ctx)
      .goals()
      .find((g) => g.id === args.goal);
    if (!goal) return { text: `没有找到目标 ${args.goal}，请先用 goals_overview 查看目标 ID。` };
    ctx.store.journal.add(scopeOf(ctx), {
      at: ctx.now(),
      actor: actorOf(ctx),
      kind: 'goal.progress',
      summary: args.note,
      goalId: goal.id,
    });
    return { text: `已记录到「${goal.title}」：${args.note}` };
  },
});
