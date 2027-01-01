import { REPEATS, formatLocal, localDayRange, parseUserTime } from '@hearth/core';
import type { Repeat } from '@hearth/core';
import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import type { Reminder } from '@hearth/store';
import { z } from 'zod';
import { defineTool } from '../tool.js';
import type { ToolContext } from '../tool.js';

const REPEAT_LABEL: Record<Repeat, string> = {
  none: '',
  daily: '每天',
  weekly: '每周',
  monthly: '每月',
  yearly: '每年',
};

const repeatSchema = z
  .enum(REPEATS as unknown as [Repeat, ...Repeat[]])
  .describe('重复：none 不重复，daily 每天，weekly 每周，monthly 每月，yearly 每年');

const timeDescription =
  '提醒时间。使用家庭时区的本地时间 "YYYY-MM-DD HH:mm"（例如 "2026-10-01 09:00"），' +
  '或带时区的 ISO 8601。只有日期时默认 09:00。相对时间（明天、下周五）请先换算成具体日期。';

function describe(r: Reminder, tz: string, withId = false): string {
  const repeat = REPEAT_LABEL[r.repeat];
  return `${withId ? `[${r.id}] ` : ''}${formatLocal(new Date(r.dueAt), tz)}${repeat ? `（${repeat}）` : ''} ${r.title}${r.note ? ` —— ${r.note}` : ''}`;
}

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

export const reminderCreate = defineTool({
  name: 'reminder_create',
  title: '创建提醒',
  description:
    '创建一个到点推送到手机的提醒。用户要求“提醒我……”，或者对话中出现需要按时处理的事项（缴费、续保、预约、吃药）时调用。',
  domain: 'reminder',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    title: z.string().min(1).max(100).describe('提醒内容，简短明确，例如“交物业费”'),
    due: z.string().min(8).max(40).describe(timeDescription),
    repeat: repeatSchema.optional(),
    note: z.string().max(500).optional().describe('补充说明，例如需要带的材料'),
  },
  preview(args, ctx) {
    let when = args.due;
    let past = false;
    try {
      const dueAt = parseUserTime(args.due, ctx.timezone);
      when = formatLocal(dueAt, ctx.timezone).slice(5, 16);
      past = dueAt.getTime() < ctx.now().getTime();
    } catch {
      /* 时间解析不了就原样显示，不阻断确认 */
    }
    const repeat = args.repeat ? REPEAT_LABEL[args.repeat] : '';
    return `创建提醒：${when}${repeat ? `（${repeat}）` : ''} ${args.title}${args.note ? ` —— ${args.note}` : ''}${past ? '（时间已过，确认后立即推送）' : ''}`;
  },
  run(args, ctx) {
    const dueAt = parseUserTime(args.due, ctx.timezone);
    const reminder = ctx.store.reminders.create(scopeOf(ctx), {
      title: args.title,
      dueAt,
      repeat: args.repeat ?? 'none',
      note: args.note,
    });
    const past = dueAt.getTime() < ctx.now().getTime();
    const when = formatLocal(dueAt, ctx.timezone).slice(5, 16);
    const repeat = REPEAT_LABEL[reminder.repeat];
    // 进管家日志，对话卡片与“管家做了什么”里都能一键撤销
    const log = ctx.store.journal.add(scopeOf(ctx), {
      at: ctx.now(),
      actor: ctx.engineId ? `engine:${ctx.engineId}` : `member:${ctx.memberId}`,
      kind: 'reminder.created',
      summary: `建了提醒：${when} ${reminder.title}`,
      undo: { type: 'reminder', reminderId: reminder.id },
    });
    return {
      text: `已创建提醒：${describe(reminder, ctx.timezone)}${past ? '\n注意：这个时间已经过去，提醒会立即推送。' : ''}`,
      data: reminder,
      card: {
        kind: 'reminder',
        title: reminder.title,
        subtitle: `${when}${repeat ? ` · ${repeat}` : ''}`,
        undo: log.id,
      },
    };
  },
});

/** 按称呼找家人：精确匹配优先，其次包含（“老婆”能匹配“我老婆”）。导出供测试。 */
export function findMember<T extends { id: string; name: string }>(
  members: T[],
  who: string,
): T | undefined {
  const w = who.trim().replace(/^我的?/, '');
  if (!w) return undefined;
  return (
    members.find((m) => m.name === w) ??
    members.find((m) => m.name.replace(/^我的?/, '') === w) ??
    members.find((m) => m.name.includes(w) || w.includes(m.name))
  );
}

/**
 * 替家人建提醒（docs/ITERATIONS.md V7）：“提醒老婆周五交物业费”。
 * 会出现在家人自己的手机上，所以按“影响他人”处理：需要主人确认后才建。
 */
export const familyRemind = defineTool({
  name: 'family_remind',
  title: '提醒家人',
  description:
    '给家里的另一位成员建一个提醒，到点推送到对方的手机。用户说“提醒老婆周五交物业费”“到点叫儿子吃药”时调用。' +
    '先确认对方是家庭成员（见情境里的家人列表）；给自己的提醒用 reminder_create。',
  domain: 'reminder',
  risk: 'write',
  external: true,
  reversible: true,
  input: {
    who: z.string().min(1).max(20).describe('家人的称呼，例如“老婆”“儿子”“妈妈”'),
    title: z.string().min(1).max(100).describe('提醒内容，例如“交物业费”'),
    due: z.string().min(8).max(40).describe(timeDescription),
    note: z.string().max(500).optional(),
  },
  preview(args, ctx) {
    const when = (() => {
      try {
        return formatLocal(parseUserTime(args.due, ctx.timezone), ctx.timezone).slice(5, 16);
      } catch {
        return args.due;
      }
    })();
    return `提醒${args.who}：${when} ${args.title}`;
  },
  run(args, ctx) {
    const members = ctx.store.households.listMembers(ctx.householdId);
    const target = findMember(members, args.who);
    if (!target) {
      return {
        text: `家里没有叫“${args.who}”的成员。现有成员：${members.map((m) => m.name).join('、')}。可以请主人在“家庭成员”里添加。`,
      };
    }
    if (target.id === ctx.memberId) {
      return { text: '这是给你自己的提醒，请改用 reminder_create。' };
    }
    const me = members.find((m) => m.id === ctx.memberId);
    const dueAt = parseUserTime(args.due, ctx.timezone);
    const reminder = ctx.store.reminders.create(
      { householdId: ctx.householdId, memberId: target.id },
      {
        title: args.title,
        dueAt,
        repeat: 'none',
        note:
          [args.note, me ? `${me.name}让管家提醒你` : undefined].filter(Boolean).join(' · ') ||
          undefined,
      },
    );
    const when = formatLocal(dueAt, ctx.timezone).slice(5, 16);
    ctx.store.journal.add(scopeOf(ctx), {
      at: ctx.now(),
      actor: ctx.engineId ? `engine:${ctx.engineId}` : `member:${ctx.memberId}`,
      kind: 'reminder.created',
      summary: `替你提醒${target.name}：${when} ${reminder.title}`,
    });
    return {
      text: `已给${target.name}建好提醒：${when} ${reminder.title}。到点会推送到${target.name}的手机。`,
      data: reminder,
      card: { kind: 'reminder', title: `提醒${target.name}：${reminder.title}`, subtitle: when },
    };
  },
});

export const reminderList = defineTool({
  name: 'reminder_list',
  title: '查看提醒',
  description: '查看用户的提醒。可以按范围筛选：今天、未来 7 天、全部未完成。',
  domain: 'reminder',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    range: z
      .enum(['today', 'next7days', 'upcoming', 'all'])
      .optional()
      .describe(
        'today 今天；next7days 未来 7 天；upcoming 全部未完成（默认）；all 含已完成和已取消',
      ),
  },
  run(args, ctx) {
    const range = args.range ?? 'upcoming';
    const scope = scopeOf(ctx);
    const now = ctx.now();
    let reminders: Reminder[];
    switch (range) {
      case 'today': {
        const { start, end } = localDayRange(now, ctx.timezone);
        reminders = ctx.store.reminders.list(scope, { from: start, to: end });
        break;
      }
      case 'next7days':
        reminders = ctx.store.reminders.list(scope, {
          from: now,
          to: new Date(now.getTime() + 7 * 24 * 3600 * 1000),
        });
        break;
      case 'upcoming':
        reminders = ctx.store.reminders.list(scope, { status: 'active' });
        break;
      case 'all':
        reminders = ctx.store.reminders.list(scope, { status: 'all', limit: 100 });
        break;
    }
    if (reminders.length === 0)
      return { text: `${PRIVATE_DATA_MARKER}\n没有符合条件的提醒。`, data: [] };
    const lines = reminders.map(
      (r) =>
        `- ${describe(r, ctx.timezone, true)}${r.status !== 'active' ? `（${r.status === 'done' ? '已完成' : '已取消'}）` : ''}`,
    );
    return {
      text: `${PRIVATE_DATA_MARKER}\n共 ${reminders.length} 条提醒：\n${lines.join('\n')}`,
      data: reminders,
    };
  },
});

export const reminderUpdate = defineTool({
  name: 'reminder_update',
  title: '修改提醒',
  description: '修改提醒的内容、时间、重复规则，或标记为已完成。先用 reminder_list 找到提醒 ID。',
  domain: 'reminder',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: z
      .string()
      .regex(/^rem_[a-f0-9]{32}$/)
      .describe('提醒 ID，形如 rem_xxx'),
    title: z.string().min(1).max(100).optional(),
    due: z.string().min(8).max(40).optional().describe(timeDescription),
    repeat: repeatSchema.optional(),
    note: z.string().max(500).optional(),
    done: z.boolean().optional().describe('true 表示标记为已完成'),
  },
  preview(args, ctx) {
    const cur = ctx.store.reminders.get(scopeOf(ctx), args.id);
    const changes: string[] = [];
    if (args.title) changes.push(`内容改为「${args.title}」`);
    if (args.due) {
      let when = args.due;
      try {
        when = formatLocal(parseUserTime(args.due, ctx.timezone), ctx.timezone).slice(5, 16);
      } catch {
        /* 原样显示 */
      }
      changes.push(`时间改为 ${when}`);
    }
    if (args.repeat) changes.push(`重复改为 ${REPEAT_LABEL[args.repeat]}`);
    if (args.note !== undefined) changes.push(`说明改为「${args.note}」`);
    if (args.done === true) changes.push('标记为已完成');
    else if (args.done === false) changes.push('恢复为未完成');
    const head = cur ? `修改提醒「${cur.title}」` : `修改提醒 ${args.id}`;
    return `${head}${changes.length ? '：' + changes.join('，') : '（无改动）'}`;
  },
  run(args, ctx) {
    const updated = ctx.store.reminders.update(scopeOf(ctx), args.id, {
      title: args.title,
      note: args.note,
      dueAt: args.due ? parseUserTime(args.due, ctx.timezone) : undefined,
      repeat: args.repeat,
      status: args.done === true ? 'done' : args.done === false ? 'active' : undefined,
    });
    if (!updated) return { text: `没有找到提醒 ${args.id}。` };
    return { text: `已更新提醒：${describe(updated, ctx.timezone)}`, data: updated };
  },
});

export const reminderDelete = defineTool({
  name: 'reminder_delete',
  title: '删除提醒',
  description: '删除一个提醒（不可恢复）。如果只是事情办完了，请用 reminder_update 标记为已完成。',
  domain: 'reminder',
  risk: 'destructive',
  external: false,
  reversible: false,
  input: {
    id: z
      .string()
      .regex(/^rem_[a-f0-9]{32}$/)
      .describe('提醒 ID，形如 rem_xxx'),
  },
  preview(args, ctx) {
    const r = ctx.store.reminders.get(scopeOf(ctx), args.id);
    return r ? `删除提醒：${describe(r, ctx.timezone)}` : `删除提醒 ${args.id}（未找到该提醒）`;
  },
  run(args, ctx) {
    const ok = ctx.store.reminders.delete(scopeOf(ctx), args.id);
    return { text: ok ? `已删除提醒 ${args.id}。` : `没有找到提醒 ${args.id}。` };
  },
});
