import { HearthError, PRESENTATION_RULES, cardInputSchema } from '@hearth/core';
import { z } from 'zod';
import { defineTool } from '../tool.js';
import type { ToolContext, ToolResult } from '../tool.js';

/*
 * card_present（R06 M3，SPEC §10.4）：引擎把"要呈现什么"描述成一张结构化卡片交上来，
 * 服务端负责一切判断——校验、净化、静默、同主题合并、Today 限量、落库，然后前端渲染。
 *
 * 关键边界：
 *   - 这是"呈现"，不改家庭事实，所以 risk=read（不进确认/审计门禁，撤销靠卡片按钮里的 tool 动作）；
 *   - 参数用的是扁平结构（card 的字段 + 一个 surface），执行器再按 z.object(input).strict() 校验；
 *     交给 CardService 前必须把 surface 剥掉——present 内部用 cardInputSchema.strict() 重解析，多带字段会被拒。
 *   - 只回 cardId，不把 Card 对象跨包传回（mcp-server 不依赖 gateway）。出卡事件由 conversation 依据 cardId 回取。
 */

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

export const cardPresent = defineTool({
  name: 'card_present',
  title: '呈现一张卡片',
  description:
    '把并列的事项、时间窗口、对比或账目整理成一张精美卡片呈现给主人，正文只留一句引导，别在文字里画表格。\n\n' +
    PRESENTATION_RULES +
    '\n\nsurface 决定卡片出现在哪：today 是当天的看板（最多同时 6 张，按优先级取舍），chat 是这次对话里跟随回复的卡片。' +
    '硬限制操作（付款、发送、删除等）永远不能做成按钮；按钮只做白名单里的写工具。',
  domain: 'card',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    ...cardInputSchema.shape,
    surface: z
      .enum(['today', 'chat'])
      .default('chat')
      .describe('卡片出现的位置：today 当天看板，chat 本次对话'),
  },
  run: (args, ctx): ToolResult => {
    const cards = ctx.services?.cards;
    if (!cards)
      throw new HearthError('not_available', '卡片服务未启用（启动时没有注入 CardService）', 503);

    // 剥掉 surface，剩下就是 cardInputSchema 的字段，交给 CardService 重新严格校验。
    const { surface, ...card } = args;
    const scope = scopeOf(ctx);
    const result = cards.present(scope, card, {
      surface,
      engineId: ctx.engineId,
      conversationId: ctx.conversationId ?? null,
    });

    if (!result.ok) {
      // 校验/静默/限量不过：如实把原因回给模型，让它改了再调或改用文字（不做静默丢弃）。
      return { text: `这张卡片没有呈现：${result.error}` };
    }
    return {
      text: result.merged
        ? `已更新今天的同名卡片（${result.cardId}），没有重复出新卡。`
        : `卡片已呈现（${result.cardId}）。正文只写一句引导即可。`,
      data: { cardId: result.cardId, merged: result.merged, surface },
    };
  },
});
