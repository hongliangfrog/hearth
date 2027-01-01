import {
  DISCLAIMER_TEXT,
  checkDecisionV2,
  decisionV2Schema,
  loanPrepay,
} from '@hearth/core';
import type { DecisionV2 } from '@hearth/core';
import { z } from 'zod';
import { defineTool } from '../tool.js';
import type { ToolContext, ToolResult } from '../tool.js';

/*
 * E5 决策卡 v2（EVOLUTION_DESIGN §4.6）。
 *   decision_card   —— 写一张带事实、量化对比、风险、推荐的决策卡（数字由确定性函数算，模型不填）
 *   decision_review —— 到回看时间，生成复盘草稿
 * 医疗/合同/理财类必须带免责；选项里必须有“先不做”。
 */
const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

/** 贷款类：用确定性函数覆盖 options[].numbers（先不做 → 基线；其余按“缩短年限”）。 */
export function applyCalc(d: DecisionV2): DecisionV2 {
  if (!d.loan) return d;
  const l = d.loan;
  const shorten = loanPrepay({ ...l, mode: 'shorten' });
  const reduce = loanPrepay({ ...l, mode: 'reduce' });
  return {
    ...d,
    options: d.options.map((o, i): DecisionV2['options'][number] => {
      if (/先不|暂不|不做|维持现状/.test(o.title)) {
        return { ...o, numbers: { interestTotal: shorten.baselineInterest, interestSaved: 0 } };
      }
      const r = /减少月供|降月供/.test(o.title) ? reduce : shorten;
      return {
        ...o,
        numbers: {
          interestTotal: r.newInterest,
          interestSaved: r.interestSaved,
          newMonthly: r.newMonthly,
          newMonths: r.newMonths,
          monthlyChange: r.monthlyChange,
          idx: i,
        },
      };
    }),
  };
}

export const decisionCard = defineTool({
  name: 'decision_card',
  title: '写一张决策卡',
  description:
    '大事（花钱 ≥2000 元、长期影响、不可逆、主人说“帮我想想”）要用它：问题与截止、已知事实（附出处）、缺什么信息、2~4 个选项（必须含“先不做”）、' +
    '每个选项的成本/收益/时间/风险/可否反悔、跨学科视角、推荐与改选条件。贷款类带 loan 参数，数字由系统计算，你不要自己算。' +
    '医疗、合同、金融、保险类必须 disclaimer=true。事实先用 facts_query 取，不要编。',
  domain: 'mind',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    card: decisionV2Schema,
    matterId: z.string().regex(/^mat_[a-f0-9]{32}$/).optional(),
  },
  run(args, ctx): ToolResult {
    const err = checkDecisionV2(args.card);
    if (err) return { text: `没有写入：${err}，改好再提交。` };
    const card = applyCalc(args.card);
    const scope = scopeOf(ctx);
    const stored = ctx.store.memos.create(scope, {
      matterId: args.matterId ?? null,
      conversationId: ctx.conversationId ?? null,
      memo: { ...card, v: 2 },
    });
    ctx.store.memos.markV2(stored.id, { domain: card.domain, deadlineAt: card.deadline });
    const rec = card.options.find((o) => o.id === card.recommend.id);
    return {
      text:
        `已写好决策卡。推荐「${rec?.title ?? ''}」：${card.recommend.why}` +
        (card.disclaimer ? `\n${DISCLAIMER_TEXT}` : '') +
        '\n这是分析和推荐，请把选项交给主人决定，不要替主人选。',
      data: stored,
      card: { kind: 'decision', title: card.question, subtitle: `推荐：${rec?.title ?? ''}` },
    };
  },
});

export const decisionReview = defineTool({
  name: 'decision_review',
  title: '复盘一个决策',
  description:
    '到了回看时间，对比“当时的预期”和“主人回填的实际结果”，写下学到了什么。已复盘的不要重复。' +
    'learned 要具体到主人的风险偏好或决策风格，之后用 user_model_learn 记下来。',
  domain: 'mind',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: z.string().min(1).max(60).describe('决策卡编号'),
    expected: z.string().max(200).describe('当时的预期'),
    actual: z.string().max(200).describe('实际结果'),
    learned: z.string().max(200).describe('学到了什么'),
  },
  run(args, ctx): ToolResult {
    const scope = scopeOf(ctx);
    const meta = ctx.store.memos.meta(scope, args.id);
    if (!meta) return { text: '没有这份决策。' };
    if (meta.review) return { text: '这份决策已经复盘过了。' };
    const ok = ctx.store.memos.setReview(scope, args.id, {
      expected: args.expected,
      actual: args.actual,
      learned: args.learned,
    });
    return { text: ok ? '已记下复盘。' : '没有写入。' };
  },
});
