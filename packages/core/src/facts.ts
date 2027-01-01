import { z } from 'zod';

/*
 * 事实层契约（EVOLUTION_DESIGN §2.2）：六类实体。
 * 合并键、涉钱规则等纯函数在 gateway/src/facts/merge.ts。
 */
export const FACT_KINDS = ['person', 'money', 'commitment', 'asset_doc', 'health', 'place'] as const;
export type FactKind = (typeof FACT_KINDS)[number];

export const factInputBase = z.object({
  title: z.string().min(1).max(120),
  confidence: z.number().min(0).max(1).default(0.8),
  attrs: z.record(z.unknown()).default({}),
});

export const personFact = factInputBase.extend({
  kind: z.literal('person'),
  name: z.string().min(1).max(30),
  relation: z.string().max(20).nullable().default(null),
  phoneTail: z.string().max(4).nullable().default(null),
  note: z.string().max(200).nullable().default(null),
});
export const moneyFact = factInputBase.extend({
  kind: z.literal('money'),
  moneyKind: z.enum(['payment', 'bill', 'subscription', 'loan', 'lend', 'insurance']),
  direction: z.enum(['in', 'out']),
  amountCents: z.number().int().nonnegative(),
  currency: z.string().max(4).default('CNY'),
  counterparty: z.string().max(60).nullable().default(null),
  category: z.string().max(20).nullable().default(null),
  accountTail: z.string().max(8).nullable().default(null),
  occurredAt: z.string().datetime(),
});
export const commitmentFact = factInputBase.extend({
  kind: z.literal('commitment'),
  who: z.string().max(30),
  toWhom: z.string().max(30).nullable().default(null),
  what: z.string().min(1).max(120),
  dueAt: z.string().datetime().nullable().default(null),
});
export const assetDocFact = factInputBase.extend({
  kind: z.literal('asset_doc'),
  docType: z.enum([
    'id_card',
    'passport',
    'driver',
    'vehicle',
    'property',
    'contract',
    'insurance',
    'warranty',
    'other',
  ]),
  holder: z.string().max(30).nullable().default(null),
  numberTail: z.string().max(8).nullable().default(null),
  issuedAt: z.string().nullable().default(null),
  expiresAt: z.string().nullable().default(null),
});
export const healthFact = factInputBase.extend({
  kind: z.literal('health'),
  person: z.string().max(30),
  healthKind: z.enum(['checkup', 'lab', 'medication', 'visit', 'vaccine']),
  metric: z.string().max(40).nullable().default(null),
  value: z.string().max(20).nullable().default(null),
  unit: z.string().max(12).nullable().default(null),
  refRange: z.string().max(24).nullable().default(null),
  abnormal: z.boolean().default(false),
  measuredAt: z.string().nullable().default(null),
});
export const placeFact = factInputBase.extend({
  kind: z.literal('place'),
  name: z.string().max(40),
  placeKind: z.enum(['home', 'work', 'school', 'hospital', 'other']).default('other'),
  addressHint: z.string().max(80).nullable().default(null),
});

export const factInputSchema = z.discriminatedUnion('kind', [
  personFact,
  moneyFact,
  commitmentFact,
  assetDocFact,
  healthFact,
  placeFact,
]);
export type FactInput = z.infer<typeof factInputSchema>;

/** 六个域（总纲 §4.1）→ 事实种类，用于“完整度”。 */
export const FACT_DOMAINS = [
  { id: 'money', title: '钱', kinds: ['money'] },
  { id: 'schedule', title: '日程', kinds: [] },
  { id: 'assets', title: '证件与资产', kinds: ['asset_doc'] },
  { id: 'health', title: '健康', kinds: ['health'] },
  { id: 'people', title: '人与承诺', kinds: ['person', 'commitment'] },
  { id: 'home', title: '家庭事务', kinds: ['place'] },
] as const;
