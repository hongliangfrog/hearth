/**
 * 卡片协议（R06 §3）。**唯一真相源就是这份 zod schema**：
 * JSON Schema（contracts/cards/card.schema.json）由 `scripts/gen-contracts.ts` 从它生成，
 * Android 的 CardDto.kt 与 `contracts/cards/examples/*.json` 对拍同一份样例。
 *
 * 设计原则：引擎只描述"要呈现什么"，不描述"怎么画"。
 * 长度上限是硬约束——超了由 CardService 拒收并让引擎重写，**不做截断**（截断出来的话不像人话）。
 */
import { z } from 'zod';

/** 字数上限（中文按字符计）。CardService 与 Android 共用这些值。 */
export const CARD_LIMITS = {
  headline: [4, 40],
  detail: 120,
  rowLabel: 4,
  rowText: 40,
  rows: [2, 6],
  caption: 8,
  title: 20,
  sub: 40,
  note: 120,
  metricLabel: 6,
  metricValue: 10,
  metrics: [2, 4],
  blocks: 3,
  actions: 2,
  actionLabel: 16,
  evidence: 5,
  batch: 6,
  deepGoal: 80,
  askPrompt: 200,
} as const;

/** 允许出现在按钮里的写工具（硬限制类永远不在这里）。 */
export const CARD_TOOL_WHITELIST = [
  'reminder_create',
  'reminder_update',
  'matter_create',
  'matter_step',
  'plan_create',
  'routine_create',
  'memory_save',
  'budget_set',
] as const;

export type CardToolName = (typeof CARD_TOOL_WHITELIST)[number];

/** 去首尾空白后限长：不给空字符串与超长内容留口子（min 默认 1，按钮类文字要更长一点才像话）。 */
const str = (max: number, min = 1) => z.string().trim().min(min).max(max);

/** 卡片上的时间胶囊： overdue 红、soon 橙、normal 灰。 */
export const timeChipSchema = z
  .object({
    text: str(12),
    at: z.string().datetime().optional(),
    urgency: z.enum(['overdue', 'soon', 'normal']).default('normal'),
  })
  .strict();

/** 内容块：五种，对应两张参考图里的三种面板 + 对照表 + 数字格。 */
export const cardBlockSchema = z.discriminatedUnion('type', [
  z
    .object({
      type: z.literal('rows'),
      rows: z
        .array(
          z
            .object({
              label: str(CARD_LIMITS.rowLabel),
              text: str(CARD_LIMITS.rowText),
              chip: timeChipSchema.optional(),
            })
            .strict(),
        )
        .min(CARD_LIMITS.rows[0])
        .max(CARD_LIMITS.rows[1]),
    })
    .strict(),
  z
    .object({
      type: z.literal('status'),
      caption: str(CARD_LIMITS.caption),
      title: str(CARD_LIMITS.title),
      sub: str(CARD_LIMITS.sub).optional(),
    })
    .strict(),
  z
    .object({
      type: z.literal('focus'),
      caption: str(CARD_LIMITS.caption),
      title: str(CARD_LIMITS.title),
      sub: str(CARD_LIMITS.sub).optional(),
    })
    .strict(),
  z
    .object({
      type: z.literal('note'),
      text: str(CARD_LIMITS.note),
    })
    .strict(),
  z
    .object({
      type: z.literal('metrics'),
      items: z
        .array(
          z
            .object({
              label: str(CARD_LIMITS.metricLabel),
              value: str(CARD_LIMITS.metricValue),
              trend: z.enum(['up', 'down', 'flat']).optional(),
            })
            .strict(),
        )
        .min(CARD_LIMITS.metrics[0])
        .max(CARD_LIMITS.metrics[1]),
    })
    .strict(),
]);

/**
 * 可以挂专家建议的对象（R06 M7，SPEC §13.2）。topic = 聊天里的任意话题（没有库内对象）。
 * `subjectRefSchema` 放在 card.ts（而非 advice.ts）：它是 `cardActionDoSchema` 里 `advise` 动作的载荷，
 * 而 advice.ts 又要用 `cardActionDoSchema`——同文件引用可避免 core 内部循环依赖（偏离 SPEC 位置，行为一致）。
 */
export const SUBJECT_KINDS = ['matter', 'plan', 'reminder', 'goal', 'calendar', 'card', 'topic'] as const;
export type SubjectKind = (typeof SUBJECT_KINDS)[number];

export const subjectRefSchema = z
  .object({
    kind: z.enum(SUBJECT_KINDS),
    /** topic 以外必填：matter/plan/reminder/card 用库内 ID；goal 用目标 ID；calendar 用 eventId（缺省校验在 AdviceService） */
    id: z.string().min(1).max(80).optional(),
    /** topic 必填（话题原文，2–60 字）；其他类型忽略，由 Hearth 从对象读取 */
    title: z.string().trim().min(2).max(60).optional(),
  })
  .strict();
export type SubjectRef = z.infer<typeof subjectRefSchema>;

/** 一次工具调用：工具名走白名单，参数由被调工具自己的 schema 校验（这里不重复定义）。 */
const toolCall = z
  .object({
    kind: z.literal('tool'),
    name: z.enum(CARD_TOOL_WHITELIST),
    args: z.record(z.unknown()),
  })
  .strict();

/** 按钮要做的事。六个 kind 各有一条明确的执行路径（§3.4）。 */
export const cardActionDoSchema = z.discriminatedUnion('kind', [
  toolCall,
  z
    .object({
      kind: z.literal('batch'),
      items: z.array(toolCall).min(1).max(CARD_LIMITS.batch),
    })
    .strict(),
  z.object({ kind: z.literal('deep'), goal: str(CARD_LIMITS.deepGoal, 4) }).strict(),
  z.object({ kind: z.literal('ask'), prompt: str(CARD_LIMITS.askPrompt, 2) }).strict(),
  z.object({ kind: z.literal('dismiss'), mute: z.enum(['topic', '24h', 'until_change']) }).strict(),
  z
    .object({
      kind: z.literal('open'),
      target: z.enum(['matter', 'reminder', 'memory', 'money', 'calendar']),
      id: z.string().max(64).optional(),
    })
    .strict(),
  // M7 专家顾问：打开（必要时生成）某个对象的专家建议页。
  z.object({ kind: z.literal('advise'), subject: subjectRefSchema }).strict(),
]);

export const cardActionSchema = z
  .object({
    label: str(CARD_LIMITS.actionLabel, 2),
    style: z.enum(['primary', 'secondary']).default('primary'),
    do: cardActionDoSchema,
  })
  .strict();

/** 引擎递交进来的样子：没有 id / createdAt / status，那些由 Hearth 生成。 */
export const cardInputSchema = z
  .object({
    /** 主题键：合并与静默都按它。小写开头，只允许小写字母数字与 _ . : -，总长 3–64。 */
    topic: z.string().regex(/^[a-z][a-z0-9_.:-]{2,63}$/),
    tag: z
      .object({
        period: z.enum(['now', 'today', 'tonight', 'tomorrow', 'week', 'month']),
        label: str(8),
        icon: z.enum([
          'clock',
          'target',
          'wallet',
          'calendar',
          'family',
          'alert',
          'spark',
          'travel',
          'health',
          'home',
        ]),
      })
      .strict(),
    tone: z.enum(['blue', 'teal', 'green', 'orange', 'purple', 'red', 'gray']).default('blue'),
    headline: str(CARD_LIMITS.headline[1], CARD_LIMITS.headline[0]),
    detail: str(CARD_LIMITS.detail).optional(),
    blocks: z.array(cardBlockSchema).max(CARD_LIMITS.blocks).default([]),
    actions: z.array(cardActionSchema).max(CARD_LIMITS.actions).default([]),
    /** 依据：每张卡都要说清"凭什么这么说"，缺项就不该出这张卡（见 PRESENTATION_RULES）。 */
    evidence: z
      .array(
        z
          .object({
            label: str(30),
            at: z.string().max(25).optional(),
            ref: z
              .object({
                kind: z.enum([
                  'txn',
                  'matter',
                  'reminder',
                  'memory',
                  'web',
                  'observation',
                  'calendar',
                ]),
                /** 内部记录 ID：只在数据里流通，永不渲染给主人（M2 净化负责这一点）。 */
                id: z.string().max(64).optional(),
                url: z.string().url().startsWith('https://').optional(),
              })
              .strict()
              .optional(),
          })
          .strict(),
      )
      .max(CARD_LIMITS.evidence)
      .default([]),
    expiresAt: z.string().datetime().optional(),
    /** Today 排序用；0–1，默认 0.5。 */
    priority: z.number().min(0).max(1).default(0.5),
  })
  .strict();

export type TimeChip = z.infer<typeof timeChipSchema>;
export type CardBlock = z.infer<typeof cardBlockSchema>;
export type CardActionDo = z.infer<typeof cardActionDoSchema>;
export type CardAction = z.infer<typeof cardActionSchema>;
export type CardInput = z.infer<typeof cardInputSchema>;
export type CardStatus = 'active' | 'done' | 'dismissed' | 'expired';

/** 落库后的样子：Hearth 补上版本、身份与状态；引擎给的字段一个不改名。 */
export type Card = CardInput & {
  v: 1;
  id: string;
  createdAt: string;
  status: CardStatus;
  /** 按钮执行后的回写文案（"已办 · 撤销"之类），只给 App 显示。 */
  result?: string;
};

/**
 * 呈现规则：butler 的 STABLE_RULES、native 的 NATIVE_PERSONA、card_present 工具描述共用这一段。
 * 只在这里写一遍，避免三个地方各说一套（引用来引用去，别复制粘贴）。
 */
export const PRESENTATION_RULES = [
  '呈现规则：',
  '- 有 3 个以上并列事项、时间窗口、对比或账目时，调用 card_present 出卡片，文字只写一句引导，不要在文字里画表格。',
  '- 文字回答先给结论，最多 3 段、每段最多 3 句；不用 # 标题；不要把任何记录编号（如 mat_、rem_ 开头的）写给主人。',
  '- 每张卡必须说清：结论、为什么是现在、依据（evidence）、按哪个按钮。缺一项就不出这张卡。',
  '- 外部信息（价格、政策、票务）必须来自 web_search / web_fetch 的结果并写进 evidence；没有就不说。',
].join('\n');
