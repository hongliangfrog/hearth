import { formatLocal, parseUserTime } from '@hearth/core';

/**
 * 待确认去重的语义键（R06 M0 / 缺陷 2）。
 * 主人把同一件事说第二遍、第三遍时，执行器不再另起一条待确认，
 * 而是更新已有的那一条——所以键必须"同一件事算出同一个值"。
 * 只有会产生待确认的写工具需要键；返回 undefined 表示该工具不去重。
 */

/** 归一化：全角转半角、转小写、去空白、去标点（中英标点都不保留），只留下汉字、字母、数字。 */
export function normTitle(s: string): string {
  return s
    .replace(/[\uFF01-\uFF5E]/g, (c) => String.fromCharCode(c.charCodeAt(0) - 0xfee0))
    .replace(/\u3000/g, ' ')
    .toLowerCase()
    .replace(/[^0-9a-z\u4e00-\u9fff]/g, '');
}

/** 家庭时区的本地日期（YYYY-MM-DD）；解析不了就退化为原串，不让去重卡住主流程。 */
function localDay(raw: string, timezone: string): string {
  try {
    return formatLocal(parseUserTime(raw, timezone), timezone).slice(0, 10);
  } catch {
    const lead = /^(\d{4}-\d{2}-\d{2})/.exec(raw.trim());
    return lead?.[1] ?? raw.trim().slice(0, 40);
  }
}

const str = (args: Record<string, unknown>, k: string): string => {
  const v = args[k];
  return typeof v === 'string' ? v.trim() : '';
};

/** 返回 undefined 表示该工具不做去重。 */
export function pendingKey(
  tool: string,
  args: Record<string, unknown>,
  timezone: string,
): string | undefined {
  switch (tool) {
    case 'reminder_create': {
      const title = normTitle(str(args, 'title'));
      const due = str(args, 'due');
      if (!title || !due) return undefined;
      return `rem:${title}:${localDay(due, timezone)}`;
    }
    case 'reminder_update': {
      const id = str(args, 'id');
      return id ? `remu:${id}` : undefined;
    }
    case 'memory_save': {
      const content = normTitle(str(args, 'content'));
      return content ? `mem:${content}` : undefined;
    }
    case 'memory_replace': {
      const id = str(args, 'id');
      return id ? `memr:${id}` : undefined;
    }
    case 'matter_create': {
      const title = normTitle(str(args, 'title'));
      return title ? `mat:${title}` : undefined;
    }
    default:
      return undefined;
  }
}
