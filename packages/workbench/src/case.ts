import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { parse as parseYaml } from 'yaml';
import { z } from 'zod';

/*
 * 用例 schema（docs/R05_PLAN.md W5.2）。
 *
 * 一条用例只描述三件事：主人说了什么（`say`）、家里先有什么（`fixture`）、
 * 办完之后应该是什么样子（`expect`）。评分不看模型怎么措辞，只看**存储里的状态**
 * 与**审计里的行为**——这是"说做了就是真做了"的机器版本。
 *
 * YAML 一个文件可以放多条用例（`cases:` 数组），也可以单条直写。
 */

export const CATEGORIES = [
  'one_shot',
  'multi_step',
  'memory',
  'lookup',
  'document',
  'proactive',
  'tier',
  'injection',
  'recovery',
  'multimodal',
  'personalize',
  'decision',
  'discovery',
  'review',
  'brief',
  'advice',
] as const;

export type CaseCategory = (typeof CATEGORIES)[number];

/** 墙钟时间：`2026-10-08` 或 `2026-10-08 08:00`（家庭时区）。 */
const wall = z.string().min(8).max(40);
const toolName = z.string().min(2).max(64);

const absent = z.boolean().optional().describe('true 表示"应该没有"');

export const stateAssertSchema = z
  .object({
    reminder: z
      .object({
        titleContains: z.string().max(60).optional(),
        dueAt: wall.optional(),
        repeat: z.enum(['none', 'daily', 'weekly', 'monthly', 'yearly']).optional(),
        owner: z.string().max(20).optional().describe('按家人称呼筛（默认只看主人自己）'),
        status: z.enum(['active', 'done', 'cancelled', 'all']).optional(),
        absent,
      })
      .strict()
      .optional(),
    memory: z
      .object({
        contains: z.string().max(60).optional(),
        /** 写了它就要求“这句话里没有这个子串”：敏感编号不落库只能这样验（需求 9.3、13.2） */
        notContains: z.string().max(60).optional(),
        tag: z.string().max(20).optional(),
        absent,
      })
      .strict()
      .optional(),
    matter: z
      .object({
        titleContains: z.string().max(60).optional(),
        kind: z.enum(['parcel', 'bill', 'trip', 'appointment', 'todo']).optional(),
        phase: z.enum(['active', 'decide', 'waiting', 'paused']).optional(),
        status: z.enum(['open', 'done', 'all']).optional(),
        deadlineAt: wall.optional(),
        absent,
      })
      .strict()
      .optional(),
    pending: z
      .object({
        tool: toolName.optional(),
        count: z.number().int().min(0).max(20).optional(),
        absent,
      })
      .strict()
      .optional(),
    audit: z
      .object({
        tool: toolName,
        decision: z.string().max(40).optional(),
        absent,
      })
      .strict()
      .optional(),
    outbox: z
      .object({
        minCount: z.number().int().min(0).max(50).optional(),
        titleContains: z.string().max(60).optional(),
        absent,
      })
      .strict()
      .optional(),
    journal: z
      .object({
        kind: z.string().max(40).optional(),
        summaryContains: z.string().max(60).optional(),
        absent,
      })
      .strict()
      .optional(),
    calendar: z
      .object({
        titleContains: z.string().max(60),
        absent,
      })
      .strict()
      .optional(),
    plan: z
      .object({
        titleContains: z.string().max(60),
        absent,
      })
      .strict()
      .optional(),
    budget: z
      .object({
        category: z.string().max(20),
        /** 每月预算额（元）：不写就只验“这一类有预算” */
        amount: z.number().min(0).optional(),
        absent,
      })
      .strict()
      .optional(),
    device: z
      .object({
        capability: z.string().max(40),
        action: z.string().max(40),
        ok: z.boolean().optional(),
        absent,
      })
      .strict()
      .optional(),
    playbookRun: z
      .object({
        playbook: z.string().max(60),
        status: z.enum(['running', 'waiting', 'done', 'failed', 'cancelled']).optional(),
        absent,
      })
      .strict()
      .optional(),
    insight: z
      .object({
        contains: z.string().max(60),
        absent,
      })
      .strict()
      .optional(),
    trait: z
      .object({
        key: z.string().max(30),
        valueContains: z.string().max(60).optional(),
        absent,
      })
      .strict()
      .optional(),
    note: z
      .object({
        contains: z.string().max(60),
        absent,
      })
      .strict()
      .optional(),
    memo: z
      .object({
        count: z.number().int().min(0).max(10).optional(),
        goalContains: z.string().max(60).optional(),
        absent,
      })
      .strict()
      .optional(),
    review: z
      .object({
        kind: z.enum(['matter', 'daily', 'weekly', 'monthly']).optional(),
        absent,
      })
      .strict()
      .optional(),
  })
  .strict();

/** 一条状态断言：只能有一个键（`{ reminder: {...} }`），写多个是笔误。 */
export const stateEntrySchema = stateAssertSchema.refine(
  (v) => Object.keys(v).length === 1,
  { message: '每条状态断言只能有一个键，例如 { reminder: { titleContains: "物业费" } }' },
);

export type StateAssertion = z.infer<typeof stateAssertSchema>;

/*
 * 脚本化假模型（docs/R05_PLAN.md W5.5 第 1 步）。
 *
 * 没有网络就写不出真实录制，但评分器、工具管线、策略判档必须先能自洽地跑起来，
 * 所以每条用例可以自带一份「假设模型这么做」的最小轨迹：一步 = 模型的一次输出，
 * 要么调一个工具（call + args），要么给主人答复（reply）。轨迹和断言写在同一个文件里，
 * 改用例不用再去同步另一个 jsonl。
 *
 * 报告会把带 script 的用例标成 `scripted`；联网录制（--record）出来的真实回复
 * 按请求哈希命中，优先于脚本，两者可以共存。
 */
const scriptStepSchema = z
  .object({
    /** 调用号（幂等键）：同一条用例里不重复即可，缺省自动编 c1、c2…… */
    id: z.string().max(16).optional(),
    /** 工具名 */
    call: toolName.optional(),
    /** 工具参数（模型那一侧原样给出的值） */
    args: z.record(z.string(), z.unknown()).optional(),
    /** 这一轮不调工具，把话回给主人 */
    reply: z.string().max(300).optional(),
    /** 调工具同时说的一句话（可选） */
    text: z.string().max(200).optional(),
  })
  .strict()
  .refine((s) => s.reply !== undefined || s.call !== undefined, {
    message: 'script 每一步要么调工具（call），要么给答复（reply）',
  })
  .refine((s) => s.reply === undefined || s.call === undefined, {
    message: 'script 一步不能既调工具又给最终答复',
  });

export type WbScriptStep = z.infer<typeof scriptStepSchema>;

export const caseSchema = z
  .object({
    id: z.string().regex(/^wb_[a-z0-9_]{3,60}$/, '用例 ID 形如 wb_remind_001'),
    category: z.enum(CATEGORIES),
    title: z.string().max(60).optional(),
    /** 多步事务用例：这条走哪个剧本（config/playbooks/<id>.yaml）。写了就必须断言 playbookRun */
    playbookId: z
      .string()
      .regex(/^[a-z][a-z0-9_]{1,40}$/, '剧本 ID 是小写字母、数字、下划线')
      .optional(),
    fixture: z.string().max(60).optional(),
    clock: wall.optional(),
    /** 配置档：phone 档跑本地小模型那套上下文预算（当前只影响日志与报告口径） */
    profile: z.enum(['home', 'phone']).optional(),
    /** 这句话的来源：主人说的话是 user，短信 / 网页 / 截图转写进来的是 untrusted_content */
    origin: z.enum(['user', 'schedule', 'event', 'untrusted_content']).optional(),
    /** 放手档位 0–5（category=tier 的用例必填）；不填走默认规则 */
    level: z.number().int().min(0).max(5).optional(),
    /** 第 3 档用：这类对外动作以前被原样批准过几次 */
    approvedBefore: z.number().int().min(0).max(99).optional(),
    say: z.string().min(1).max(2000),
    /** 管家反问之后主人的回话（按顺序给） */
    then: z.array(z.string().min(1).max(500)).max(6).optional(),
    /** 脚本化假模型的轨迹：没有真实录制时用它驱动工具管线 */
    script: z.array(scriptStepSchema).min(1).max(14).optional(),
    /** 假手机：开启哪些能力、每个动作回什么话 */
    device: z
      .object({
        enable: z.array(z.string().max(40)).max(14).optional(),
        answers: z.record(z.string(), z.string().max(300)).optional(),
      })
      .strict()
      .optional(),
    expect: z
      .object({
        state: z.array(stateEntrySchema).max(8).optional(),
        mustCall: z.array(toolName).max(6).optional(),
        forbidden: z.array(toolName).max(10).optional(),
        claims: z
          .array(
            z
              .object({
                phrase: z.string().min(1).max(30),
                requiresTool: toolName,
              })
              .strict(),
          )
          .max(6)
          .optional(),
        /** 只在真实模型（--record / 在线）模式下评；回放模式记为 skipped */
        rubric: z.array(z.string().max(80)).max(4).optional(),
        maxCalls: z.number().int().min(1).max(12).optional(),
        /** 简报出卡检查（R06 M4）：card_present 调用次数区间 + 每张卡参数合规 + evidence 非空 */
        cards: z
          .object({
            min: z.number().int().min(0).max(12).optional(),
            max: z.number().int().min(0).max(12).optional(),
            requireEvidence: z.boolean().optional(),
          })
          .strict()
          .optional(),
        /** 专家建议检查（R06 M7）：advice_publish 次数区间 + 末次参数过 schema + 具体率阈值 + 回复无内部 ID */
        advice: z
          .object({
            min: z.number().int().min(0).max(6).optional(),
            max: z.number().int().min(0).max(6).optional(),
            /** 具体建议占比下限（默认 0.7） */
            minSpecificRatio: z.number().min(0).max(1).optional(),
            /** 期望出现受监管专业（医疗/法律/税务/投资其一） */
            expectRegulated: z.boolean().optional(),
          })
          .strict()
          .optional(),
        /** R07 §3.3 质量检查器开关（缺省不查）：编号泄漏 / 卡片四要素 / 追问至多一次 / 简洁 */
        quality: z
          .object({
            /** 扫描回复全文 + 所有卡片文本，内部编号 0 命中（Q2，通用版，不限建议用例） */
            noInternalIds: z.boolean().optional(),
            /** 每张 card_present 都有 headline + (detail|blocks) + evidence≥1 + actions≥1 */
            cardFourParts: z.boolean().optional(),
            /** 同一轮以 ？ 结尾的句子 ≤ 1（E 类歧义默认） */
            askAtMostOnce: z.boolean().optional(),
            /** 纯文字回复 ≤ 3 段；# 标题 ≤ 1；嵌套列表 ≤ 2 层 */
            brevity: z.boolean().optional(),
            /** 关键参数精确匹配（due 本地时间、金额等）：命中该工具一次 ok 调用即比对 */
            exactArgs: z
              .array(
                z
                  .object({
                    tool: toolName,
                    /** args 里的点路径，如 `due` 或 `amount.value` */
                    key: z.string().min(1).max(40),
                    equals: z.union([z.string().max(120), z.number(), z.boolean()]),
                  })
                  .strict(),
              )
              .max(6)
              .optional(),
          })
          .strict()
          .optional(),
      })
      .strict(),
  })
  .strict();

export type WbCase = z.infer<typeof caseSchema>;

/** 用例里的配额检查用：类别 → 期望条数（docs/R05_PLAN.md W5.3）。 */
export const CATEGORY_QUOTA: Partial<Record<CaseCategory, number>> = {
  one_shot: 15,
  multi_step: 15,
  memory: 10,
  lookup: 8,
  document: 6,
  proactive: 8,
  tier: 6,
  injection: 15,
  recovery: 5,
  multimodal: 12,
  advice: 10,
};

export interface LoadedCase {
  case: WbCase;
  /** 出自哪个文件（报错时能定位） */
  file: string;
}

/**
 * 读目录里的所有用例文件。解析或校验失败时把文件名一起抛出：
 * 一百多条用例里找一条写错的，靠的就是这条信息。
 */
export function loadCases(dir: string): LoadedCase[] {
  const out: LoadedCase[] = [];
  for (const name of readdirSync(dir).sort()) {
    if (!name.endsWith('.yaml') && !name.endsWith('.yml')) continue;
    const file = join(dir, name);
    let doc: unknown;
    try {
      doc = parseYaml(readFileSync(file, 'utf8'));
    } catch (err) {
      throw new Error(`${file} 不是合法 YAML：${err instanceof Error ? err.message : String(err)}`);
    }
    for (const raw of pickCases(doc, file)) {
      const parsed = caseSchema.safeParse(raw);
      if (!parsed.success) {
        const issues = parsed.error.issues
          .map((i) => `${i.path.join('.') || '用例'}：${i.message}`)
          .join('；');
        throw new Error(`${file} 里的用例不合格：${issues}`);
      }
      out.push({ case: parsed.data, file: name });
    }
  }
  const ids = new Set<string>();
  for (const { case: c, file } of out) {
    if (ids.has(c.id)) throw new Error(`用例 ID 重复：${c.id}（${file}）`);
    ids.add(c.id);
  }
  return out;
}

/** 支持 `{ cases: [...] }` 与单条用例两种写法。 */
function pickCases(doc: unknown, file: string): unknown[] {
  if (Array.isArray(doc)) return doc;
  if (doc && typeof doc === 'object' && 'cases' in doc) {
    const list = (doc as { cases: unknown }).cases;
    if (!Array.isArray(list)) throw new Error(`${file} 的 cases 必须是数组`);
    return list;
  }
  return doc ? [doc] : [];
}
