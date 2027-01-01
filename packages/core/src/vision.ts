import { z } from 'zod';

/*
 * 看图抽取契约（EVOLUTION_DESIGN §4.3）：八类图片的结构化字段。
 * 所有字段可空：看不清就写 null，不许猜。证件/卡号只留尾 4 位。
 * 这是视觉输出校验的唯一来源；gateway/src/vision/extract.ts 按它解析。
 */
export const IMAGE_TYPES = [
  'bill',
  'receipt',
  'id_doc',
  'policy',
  'medical',
  'chat',
  'ticket',
  'school',
  'other',
] as const;
export type ImageType = (typeof IMAGE_TYPES)[number];

const s = (n = 80) => z.string().max(n).nullable().default(null);
const n = () => z.number().finite().nullable().default(null);

export const billFields = z.object({
  issuer: s(),
  amount: n(),
  dueDate: s(20),
  accountTail: s(8),
});
export const receiptFields = z.object({
  merchant: s(),
  amount: n(),
  date: s(20),
  category: s(20),
});
export const idDocFields = z.object({
  docType: s(20),
  holder: s(30),
  expiresAt: s(20),
  numberTail: s(8),
});
export const policyFields = z.object({
  insurer: s(),
  subject: s(),
  premium: n(),
  startDate: s(20),
  endDate: s(20),
  renewDate: s(20),
});
export const medicalFields = z.object({
  person: s(30),
  date: s(20),
  items: z
    .array(
      z.object({
        name: z.string().max(40),
        value: z.string().max(20).nullable().default(null),
        unit: z.string().max(12).nullable().default(null),
        refRange: z.string().max(24).nullable().default(null),
        abnormal: z.boolean().default(false),
      }),
    )
    .max(40)
    .default([]),
});
export const chatFields = z.object({
  people: z.array(z.string().max(30)).max(10).default([]),
  agreements: z
    .array(
      z.object({
        who: z.string().max(30).nullable().default(null),
        what: z.string().max(100),
        when: z.string().max(40).nullable().default(null),
        where: z.string().max(60).nullable().default(null),
      }),
    )
    .max(10)
    .default([]),
});
export const ticketFields = z.object({
  mode: s(12),
  number: s(20),
  departAt: s(30),
  from: s(30),
  to: s(30),
  seat: s(20),
});
export const schoolFields = z.object({
  child: s(30),
  item: s(100),
  dueDate: s(20),
  prepare: z.array(z.string().max(40)).max(10).default([]),
});
export const otherFields = z.object({}).passthrough();

export const FIELD_SCHEMAS = {
  bill: billFields,
  receipt: receiptFields,
  id_doc: idDocFields,
  policy: policyFields,
  medical: medicalFields,
  chat: chatFields,
  ticket: ticketFields,
  school: schoolFields,
  other: otherFields,
} as const;

/** 模型直接输出的外壳：先判类型，再给该类型字段。 */
export const visionOutputSchema = z.object({
  type: z.enum(IMAGE_TYPES),
  summary: z.string().max(200).default(''),
  confidence: z.number().min(0).max(1).default(0.7),
  fields: z.record(z.unknown()).default({}),
});

export interface VisionExtract {
  type: ImageType;
  fields: Record<string, unknown>;
  summary: string;
  confidence: number;
  /** 金额/日期在 OCR 里找不到，需要主人核对 */
  needsConfirm: boolean;
}

/** 按类型校验字段；失败返回 undefined。 */
export function parseFields(type: ImageType, raw: unknown): Record<string, unknown> | undefined {
  const r = FIELD_SCHEMAS[type].safeParse(raw ?? {});
  return r.success ? (r.data as Record<string, unknown>) : undefined;
}

/** 给模型的字段说明（拼进提示词）。 */
export const VISION_FIELD_HELP: Record<ImageType, string> = {
  bill: 'issuer(机构), amount(数字,元), dueDate(YYYY-MM-DD), accountTail(户号/卡号后4位)',
  receipt: 'merchant, amount(数字,元), date(YYYY-MM-DD), category',
  id_doc: 'docType(身份证/护照/驾照/行驶证…), holder, expiresAt(YYYY-MM-DD), numberTail(号码后4位,不许写完整号码)',
  policy: 'insurer, subject(被保对象), premium(数字), startDate, endDate, renewDate',
  medical: 'person, date, items[{name,value,unit,refRange,abnormal}]',
  chat: 'people[], agreements[{who,what,when,where}]',
  ticket: 'mode(train/flight), number, departAt, from, to, seat',
  school: 'child, item, dueDate, prepare[]',
  other: '无字段',
};
