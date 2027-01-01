import { FACT_KINDS } from '@hearth/core';
import { z } from 'zod';
import { defineTool } from '../tool.js';
import type { ToolContext, ToolResult } from '../tool.js';

/*
 * E3 事实层工具（EVOLUTION_DESIGN §4.4）。
 *   facts_query  —— 按域和关键词查事实，结果附出处（read）
 *   facts_upsert —— 主人口述的信息入账（write，可撤销）；合并/置信度/出处在 FactService
 */
const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

const KIND_LABEL: Record<string, string> = {
  person: '人',
  money: '钱',
  commitment: '承诺',
  asset_doc: '证件资产',
  health: '健康',
  place: '地点',
};

export const factsQuery = defineTool({
  name: 'facts_query',
  title: '查事实账本',
  description:
    '查主人账本里的事实：钱（账单、消费）、证件资产（到期日）、健康（指标）、承诺、人。' +
    '回答“我的护照什么时候到期”“这个月给房东转了多少”这类问题时先用它。结果带出处和是否待确认，回答时要说明来源。',
  domain: 'mind',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    kind: z.enum(FACT_KINDS).optional().describe('事实种类，不填则全部'),
    q: z.string().max(40).optional().describe('关键词'),
    dueWithinDays: z.number().int().min(1).max(730).optional().describe('只看多少天内到期的'),
    limit: z.number().int().min(1).max(30).default(10),
  },
  run(args, ctx): ToolResult {
    const list = ctx.store.facts.list(scopeOf(ctx), {
      kind: args.kind,
      q: args.q,
      dueWithinDays: args.dueWithinDays,
      limit: args.limit,
    });
    if (list.length === 0) return { text: '账本里没有查到相关的记录。' };
    const lines = list.map((f) => {
      const srcs = ctx.store.facts.sources(f.id);
      const from = srcs.map((s) => s.label ?? '来源未知').slice(0, 2).join('、');
      const due = f.dueAt ? `，到期 ${f.dueAt.slice(0, 10)}` : '';
      const mark = f.verifiedAt ? '' : f.confidence < 0.6 ? '（待确认）' : '';
      return `- [${KIND_LABEL[f.kind] ?? f.kind}] ${f.title}${due}${mark}  出处：${from || '主人口述'}`;
    });
    return { text: lines.join('\n'), data: list };
  },
});

export const factsUpsert = defineTool({
  name: 'facts_upsert',
  title: '把信息记进账本',
  description:
    '主人口述或确认的信息入账：证件到期日、承诺、健康指标、家人联系等。入账后会按到期日自动提醒。' +
    'fact 的字段按 kind 给：money 需要 moneyKind/direction/amountCents/occurredAt；asset_doc 需要 docType、expiresAt；' +
    'commitment 需要 who/what；health 需要 person/healthKind；person 需要 name；place 需要 name。证件号只写后 4 位。',
  domain: 'mind',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    fact: z.record(z.unknown()).describe('事实对象，必须含 kind 和 title'),
  },
  run(args, ctx): ToolResult {
    const svc = ctx.services?.facts;
    if (!svc) return { text: '事实账本服务未启用。' };
    const r = svc.upsert(scopeOf(ctx), { confidence: 1, ...args.fact }, '主人口述');
    if (!r.ok) return { text: `没有入账：${r.error}` };
    return {
      text: r.conflict ? '这条和账上已有的记录对不上，已先放一边，请主人核对。' : r.created ? '已记进账本。' : '账上已有这条，已合并。',
      data: r,
    };
  },
});
