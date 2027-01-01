import { adviceInputSchema } from '@hearth/core';
import { defineTool } from '../tool.js';
import type { ToolContext, ToolResult } from '../tool.js';

/*
 * advice_publish（R06 M7，SPEC §13.7）：引擎在"专家建议"的绑定会话里，把整理好的跨学科建议
 * 提交成第 N 版。校验、净化、补全专业元数据、存版本、发通知都在 AdviceService 里，这里只做转发。
 *
 * 关键边界：
 *   - 这是"呈现/落库建议"，不改家庭事实，risk=read（撤销靠建议里的 plan[].do 按钮，不靠这条）；
 *   - 只能在专家建议会话里用：靠 ctx.conversationId 定位 advice（非绑定会话 publish 会返回原因）；
 *   - mcp-server 不依赖 gateway，AdviceService 由 bootstrap 通过 AgentServices.advice 注入。
 */

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

export const advicePublish = defineTool({
  name: 'advice_publish',
  title: '发布专家建议',
  description:
    '在"专家建议"会话里，把整理好的跨学科建议提交给主人看（第一次生成或讨论后更新都用它，每次提交完整内容）。' +
    '只能在专家建议会话里用；普通对话里不要调用。参数结构见 schema，不合格会返回原因，改了再提交。',
  domain: 'advice',
  risk: 'read',
  external: false,
  reversible: true,
  input: { advice: adviceInputSchema },
  run: (args, ctx): ToolResult => {
    if (!ctx.services?.advice) return { text: '专家建议服务未启用。' };
    if (!ctx.conversationId) return { text: '没有会话信息，不能发布建议。' };
    const r = ctx.services.advice.publish(scopeOf(ctx), ctx.conversationId, args.advice, ctx.engineId);
    return r.ok ? { text: `已发布第 ${String(r.version)} 版建议。`, data: r } : { text: `没有发布：${r.error}` };
  },
});
