import { z } from 'zod';

/*
 * 决策卡 v2（EVOLUTION_DESIGN §4.6）。量化数字(numbers)只由 gateway/src/decide/calc.ts 填写，模型不填。
 */
export const DECISION_DOMAINS = [
  'finance',
  'insurance',
  'education',
  'medical',
  'purchase',
  'contract',
  'other',
] as const;
export type DecisionDomain = (typeof DECISION_DOMAINS)[number];

export const decisionV2Schema = z.object({
  question: z.string().min(1).max(80),
  deadline: z.string().datetime().nullable().default(null),
  domain: z.enum(DECISION_DOMAINS),
  facts: z
    .array(z.object({ text: z.string().max(120), source: z.string().max(60) }))
    .max(8)
    .default([]),
  missing: z
    .array(z.object({ what: z.string().max(60), how: z.string().max(80) }))
    .max(4)
    .default([]),
  options: z
    .array(
      z.object({
        id: z.string().min(1).max(4),
        title: z.string().max(30),
        cost: z.string().max(60),
        benefit: z.string().max(60),
        time: z.string().max(40),
        risk: z.string().max(80),
        reversible: z.enum(['yes', 'partly', 'no']),
        numbers: z.record(z.number()).optional(),
      }),
    )
    .min(2)
    .max(4),
  perspectives: z
    .array(z.object({ discipline: z.string().max(20), view: z.string().max(120) }))
    .max(3)
    .default([]),
  recommend: z.object({
    id: z.string().max(4),
    why: z.string().max(160),
    switchIf: z.string().max(100),
  }),
  next: z.array(z.string().max(60)).max(3).default([]),
  disclaimer: z.boolean().default(false),
  /** 贷款类参数：有就由 calc.ts 计算并覆盖 options[].numbers */
  loan: z
    .object({
      principal: z.number().positive(),
      annualRate: z.number().min(0).max(1),
      monthsLeft: z.number().int().positive(),
      prepay: z.number().positive(),
    })
    .optional(),
});
export type DecisionV2 = z.infer<typeof decisionV2Schema>;

/** 医疗、合同、投资类必须带免责。 */
export function needsDisclaimer(domain: DecisionDomain): boolean {
  return domain === 'medical' || domain === 'contract' || domain === 'finance' || domain === 'insurance';
}

export const DISCLAIMER_TEXT = '仅供参考，重大事项请咨询专业人士。';

/** 校验 v2 决策卡并检查结构约束；返回错误文字或 undefined。 */
export function checkDecisionV2(d: DecisionV2): string | undefined {
  if (!d.options.some((o) => o.id === d.recommend.id)) return `推荐的选项 ${d.recommend.id} 不在选项里`;
  const ids = new Set(d.options.map((o) => o.id));
  if (ids.size !== d.options.length) return '选项编号重复';
  if (!d.options.some((o) => /先不|暂不|不做|维持现状/.test(o.title))) return '选项里必须包含“先不做”';
  if (needsDisclaimer(d.domain) && !d.disclaimer) return '该领域必须带免责提示（disclaimer=true）';
  return undefined;
}
