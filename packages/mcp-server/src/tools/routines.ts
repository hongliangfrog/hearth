import { REPEATS, formatLocal, parseUserTime } from '@hearth/core';
import type { Repeat } from '@hearth/core';
import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import { z } from 'zod';
import { defineTool } from '../tool.js';
import type { ToolContext } from '../tool.js';

/*
 * 定时任务（docs/BENCHMARK.md T1，对标 ChatGPT Tasks）：主人交代一件“到点就去做”的事，
 * 到点由管家在后台执行（和“交代的事”一样），结果推送给主人。
 * 与提醒的区别：提醒只是到点响一下；定时任务是到点让管家去“做”——查、整理、总结、跟进。
 */

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

const REPEAT_LABEL: Record<Repeat, string> = {
  none: '一次',
  daily: '每天',
  weekly: '每周',
  monthly: '每月',
  yearly: '每年',
};

export const routineCreate = defineTool({
  name: 'routine_create',
  title: '定一个定时任务',
  description:
    '主人要你到点去“做”一件事（不是只提醒他）时调用：“每周五晚上 8 点帮我列下周安排”“每月 1 号帮我看看上个月花销”' +
    '“明天早上 7 点查一下天气告诉我要不要带伞”。到点你会在后台执行 prompt，把结果推送给主人。' +
    '只需要到点提醒主人自己做的，用 reminder_create。',
  domain: 'routine',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    title: z.string().min(2).max(40).describe('简短名字，例如“周五排下周”'),
    prompt: z
      .string()
      .min(4)
      .max(1000)
      .describe(
        '到点时你要做的事，写清楚要查什么、输出什么，例如“看下周的日程、提醒和事务，按天列出，指出冲突和要提前准备的”',
      ),
    first: z.string().min(8).max(40).describe('第一次执行时间，本地时间 "YYYY-MM-DD HH:mm"'),
    repeat: z
      .enum(REPEATS as unknown as [Repeat, ...Repeat[]])
      .optional()
      .describe('none 一次（默认）、daily、weekly、monthly、yearly'),
  },
  run(args, ctx) {
    const at = parseUserTime(args.first, ctx.timezone);
    if (at.getTime() < ctx.now().getTime() - 60_000)
      return { text: '第一次执行时间已经过去了，请给一个将来的时间。' };
    const repeat = args.repeat ?? 'none';
    const r = ctx.store.routines.create(scopeOf(ctx), {
      title: args.title,
      prompt: args.prompt,
      repeat,
      nextAt: at,
    });
    const when = `${formatLocal(at, ctx.timezone).slice(5, 16)}${repeat === 'none' ? '' : ` 起${REPEAT_LABEL[repeat]}`}`;
    return {
      text: `好，${when} 我会去做：${r.title}（${r.id}）。`,
      data: r,
      card: { kind: 'reminder', title: `定时任务：${r.title}`, subtitle: when },
    };
  },
});

export const routineList = defineTool({
  name: 'routine_list',
  title: '查看定时任务',
  description: '列出主人交代的定时任务。',
  domain: 'routine',
  risk: 'read',
  external: false,
  reversible: true,
  input: {},
  run(_args, ctx) {
    const list = ctx.store.routines.list(scopeOf(ctx));
    if (list.length === 0) return { text: '没有定时任务。' };
    return {
      text: `${PRIVATE_DATA_MARKER}\n${list
        .map(
          (r) =>
            `- [${r.id}] ${r.title} · 下次 ${formatLocal(new Date(r.nextAt), ctx.timezone).slice(5, 16)} · ${REPEAT_LABEL[r.repeat]}\n  要做：${r.prompt.slice(0, 120)}`,
        )
        .join('\n')}`,
      data: list,
    };
  },
});

export const routineCancel = defineTool({
  name: 'routine_cancel',
  title: '取消定时任务',
  description: '主人说“不用再做那个了”时取消。先用 routine_list 找到 ID。',
  domain: 'routine',
  risk: 'write',
  external: false,
  reversible: true,
  input: { id: z.string().regex(/^rtn_[a-f0-9]{32}$/) },
  run(args, ctx) {
    return {
      text: ctx.store.routines.cancel(scopeOf(ctx), args.id) ? '已取消。' : '没有这个定时任务。',
    };
  },
});
