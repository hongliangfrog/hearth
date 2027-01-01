import { HearthError, errorMessage } from '@hearth/core';
import { z } from 'zod';
import { defineTool } from '../tool.js';
import type { PlaybookAction, ToolContext } from '../tool.js';

/*
 * 剧本工具（docs/R05_PLAN.md W3.3，需求 8.2、8.3、8.5）。
 *
 * 依赖方向：本文件**不能** import @hearth/playbooks——剧本实现由 bootstrap 注入到
 * ctx.services.playbooks（见 tool.ts 的 PlaybookServices 窄接口）。
 *
 * 与硬限制的关系：剧本本身不执行任何动作，每一步仍然走工具管线（授权、档位、审计）。
 * schema 已禁止把「付款 / 签署 / 用药决定 / 删除数据」写成 auto 步骤，所以 handoff 步骤
 * 只会把材料准备好、交回主人，由主人自己完成。
 */

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

/** 取剧本服务；没接线就如实报错，不假装成功。 */
function svc(ctx: ToolContext) {
  const s = ctx.services?.playbooks;
  if (!s) throw new HearthError('not_available', '剧本服务未启用（配置里没有可加载的剧本）', 503);
  return s;
}

const PB_ID = /^[a-z][a-z0-9_]{1,40}$/;
const RUN_ID = /^pbr_[a-f0-9]{32}$/;
const DRAFT_ID = /^pbd_[a-f0-9]{32}$/;
const MATTER_ID = /^mat_[a-f0-9]{32}$/;

/** 下一步动作 → 给模型看的一行话。 */
export function actionText(a: PlaybookAction): string {
  switch (a.type) {
    case 'ask':
      return `要先问主人一件事：${a.text ?? ''}（记下答案时用 key「${a.key ?? ''}」）`;
    case 'do':
      return `下一步（第 1 类：你自己做）：${a.title ?? ''} — ${a.text ?? ''}`;
    case 'wait':
      return `下一步是等外部回音：${a.title ?? ''}，等 ${a.days ?? '?'} 天没回音就催办。${a.text ?? ''}`;
    case 'decide':
      return `要请主人决定：${a.text ?? ''}（选项：${(a.options ?? []).join(' / ')}）`;
    case 'handoff':
      return `这一步交回主人自己做：${a.title ?? ''}。你只能把材料准备好：${a.text ?? ''}`;
    case 'done':
      return '剧本已经走完，没有待办了。';
    default:
      return '剧本状态未知。';
  }
}

export const playbookList = defineTool({
  name: 'playbook_list',
  title: '看看有哪些剧本',
  description:
    '列出家里配好的剧本（一件常见事情的标准做法，例如「交物业费」「续保」「约疫苗」）。' +
    '想知道某件事有没有现成流程、或者要告诉主人「这事我有剧本」时调用。',
  domain: 'butler',
  risk: 'read',
  external: false,
  reversible: true,
  input: {},
  run(_args, ctx) {
    const list = svc(ctx).list();
    if (list.length === 0) return { text: '目前还没有可用的剧本。' };
    return {
      text: list
        .map((p) => `- ${p.id}：${p.title}${p.example ? `（例：「${p.example}」）` : ''}`)
        .join('\n'),
      data: list,
    };
  },
});

export const playbookStart = defineTool({
  name: 'playbook_start',
  title: '按剧本办一件事',
  description:
    '主人要办的事有现成剧本时调用，把剧本套到这件事上。缺的信息剧本会自己问（同一个问题只问一次）。' +
    '**只有标注为 auto / wait 的步骤你自己做；handoff 步骤（付款、签署、用药、代发）只准备材料，必须交回主人**，' +
    '任何档位都一样。可以先用 playbook_list 看有哪些剧本。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    playbook: z
      .string()
      .regex(PB_ID, '剧本 ID 是小写字母、数字、下划线')
      .describe('剧本 ID，来自 playbook_list'),
    matterId: z.string().regex(MATTER_ID).optional().describe('挂到哪件已有的事务上（建议给）'),
    inputs: z
      .record(z.string(), z.any())
      .optional()
      .describe('已经知道的信息，键用剧本里 needs 的 key，避免重复问主人'),
  },
  run(args, ctx) {
    const s = svc(ctx);
    const known = s.list().find((p) => p.id === args.playbook);
    if (!known) return { text: `没有剧本「${args.playbook}」，先用 playbook_list 看看有哪些。` };
    let started;
    try {
      started = s.start(scopeOf(ctx), args.playbook, {
        matterId: args.matterId,
        inputs: args.inputs,
      });
    } catch (err) {
      return { text: `套剧本失败：${errorMessage(err)}` };
    }
    const lines = [
      `${started.created ? `已按剧本「${known.title}」开始` : `这件事本来就在「${known.title}」的剧本里`}`,
      `运行编号 ${started.runId}。`,
      actionText(started.action),
    ];
    return {
      text: lines.join('\n'),
      data: { runId: started.runId, created: started.created, action: started.action, playbookId: known.id },
      card: { kind: 'matter', title: `剧本：${known.title}`, subtitle: started.action.title ?? started.action.text },
    };
  },
});

export const playbookAnswer = defineTool({
  name: 'playbook_answer',
  title: '回答剧本要的信息',
  description:
    '主人回答了剧本问的那个信息时调用，把答案记下来，然后告诉你下一步做什么。' +
    'key 用 playbook_start 或上一次返回里给的那个 key。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    runId: z.string().regex(RUN_ID),
    key: z.string().regex(/^[a-z][a-z0-9_]{1,40}$/),
    value: z.string().min(1).max(200),
  },
  preview: (args) => `把「${args.key} = ${args.value}」记进这个剧本的运行里，继续往下走。`,
  run(args, ctx) {
    const action = svc(ctx).answer(scopeOf(ctx), args.runId, args.key, args.value);
    return {
      text: `记下了。${actionText(action)}`,
      data: { runId: args.runId, action },
    };
  },
});

export const playbookStepDone = defineTool({
  name: 'playbook_step_done',
  title: '剧本这一步做完了',
  description:
    '你确认剧本当前这一步真的做完之后调用（做没做完以存储里的结果为准，不要凭印象）。' +
    '交回主人的那一步，要等主人说办好了才能调。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: { runId: z.string().regex(RUN_ID) },
  run(args, ctx) {
    const action = svc(ctx).stepDone(scopeOf(ctx), args.runId);
    return { text: `这一步算完成。${actionText(action)}`, data: { runId: args.runId, action } };
  },
});

export const playbookDraftList = defineTool({
  name: 'playbook_draft_list',
  title: '看看起草了什么剧本',
  description:
    '同一类事务办到第三次、又还没有剧本时，管家会自己起草一份流程给主人过目。这里列出等待主人批准的草稿。',
  domain: 'butler',
  risk: 'read',
  external: false,
  reversible: true,
  input: {},
  run(_args, ctx) {
    const s = svc(ctx);
    if (!s.pendingDrafts) return { text: '这个版本没有启用剧本起草。' };
    const drafts = s.pendingDrafts(ctx.householdId);
    if (drafts.length === 0) return { text: '没有等待批准的剧本草稿。' };
    return {
      text: drafts.map((d) => `- ${d.id}：${d.kind}（${d.steps} 步）— 等主人批准`).join('\n'),
      data: drafts,
    };
  },
});

export const playbookDraftDecide = defineTool({
  name: 'playbook_draft_decide',
  title: '按主人的意思处理剧本草稿',
  description:
    '主人明确说「就用这个流程」或「不用这个流程」时调用，把结果记下来。' +
    '批准才会把草稿变成真剧本，没批准前它什么都不会执行。你**不能替主人决定**：没听到主人明确表态就不要调用。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    draftId: z.string().regex(DRAFT_ID),
    approve: z.boolean().describe('主人同意采用为 true；拒绝为 false'),
  },
  preview: (args) =>
    args.approve
      ? '把这份草稿写成一个真剧本文件，以后同类事务可以照着做。'
      : '标记这份草稿为不采用，不写任何文件。',
  run(args, ctx) {
    const s = svc(ctx);
    if (!s.decideDraft) return { text: '这个版本没有启用剧本起草。' };
    const r = s.decideDraft(scopeOf(ctx), args.draftId, args.approve);
    if (!r.ok) return { text: `没能处理这份草稿：${r.error ?? '原因不明'}` };
    return {
      text: args.approve
        ? `好，已经采用为剧本${r.file ? `（${r.file}）` : ''}，以后同类事务我会照着它做。`
        : '好，这份草稿不采用，我不会再用它。',
      data: { draftId: args.draftId, approved: args.approve, file: r.file },
      card: { kind: 'matter', title: args.approve ? '剧本已采用' : '剧本草稿已退回' },
    };
  },
});
