import { z } from 'zod';

/*
 * 剧本（需求 8.3、8.4、22.4）：把"交物业费""续保""约疫苗"这类常见事务，写成一份可以被管家照着做的步骤表。
 *
 * 剧本不执行任何动作，只描述：
 *   - 需要主人提供什么（needs，只问一次）；
 *   - 分几步，每步是什么性质（自己做 / 等外部 / 请主人决定 / 提醒主人自己做）；
 *   - 每步的提示和用到的工具。
 * 真正执行仍然走工具管线（授权、档位、审计）。付款、签署、医疗决定、以主人名义对外发送等
 * 硬限制步骤只能是 handoff（交回主人），schema 直接拒绝把它们写成自动执行。
 */

export const STEP_KINDS = ['auto', 'wait', 'decide', 'handoff'] as const;
export type StepKind = (typeof STEP_KINDS)[number];

/** 永远不能自动执行的动作关键词（写进 auto / wait 步骤的 tool 或 hint 会被拒绝）。 */
export const HARD_LIMIT_WORDS = ['付款', '支付', '转账', '汇款', '签字', '签署', '签约', '诊断', '用药决定', '删除数据'];

const idSchema = z.string().regex(/^[a-z][a-z0-9_]{1,40}$/, '应为小写字母、数字、下划线');

export const needSchema = z.object({
  key: idSchema,
  /** 向主人提问的话 */
  ask: z.string().min(2).max(80),
  /** 可选：从记忆里按这个关键词先找答案，找得到就不问 */
  memoryHint: z.string().max(40).optional(),
  type: z.enum(['text', 'date', 'amount', 'choice']).default('text'),
  choices: z.array(z.string().min(1).max(20)).max(8).optional(),
});

export const stepSchema = z
  .object({
    id: idSchema,
    title: z.string().min(2).max(40),
    kind: z.enum(STEP_KINDS),
    /** 给管家的做法提示（可以引用 {{key}} 占位符） */
    hint: z.string().max(300).optional(),
    /** 该步会用到的工具名（仅作提示和评测校验，不是授权） */
    tools: z.array(z.string().min(2).max(60)).max(6).default([]),
    /** kind=wait：等多少天没回音就催办 */
    waitDays: z.number().int().min(1).max(60).optional(),
    /** kind=decide：请主人决定的问题和选项 */
    question: z.string().max(100).optional(),
    options: z.array(z.string().min(1).max(30)).min(2).max(5).optional(),
    /** 相对事务截止的提前量（天）：到这个时间还没做就上提醒；可选 */
    dueOffsetDays: z.number().int().min(0).max(365).optional(),
  })
  .superRefine((s, ctx) => {
    if (s.kind === 'decide' && (!s.question || !s.options)) {
      ctx.addIssue({ code: 'custom', message: 'decide 步骤需要 question 和 options' });
    }
    if (s.kind === 'wait' && !s.waitDays) {
      ctx.addIssue({ code: 'custom', message: 'wait 步骤需要 waitDays' });
    }
    if (s.kind === 'auto' || s.kind === 'wait') {
      const text = `${s.title} ${s.hint ?? ''} ${s.tools.join(' ')}`;
      const hit = HARD_LIMIT_WORDS.find((w) => text.includes(w));
      if (hit) {
        ctx.addIssue({
          code: 'custom',
          message: `含有硬限制动作“${hit}”，只能写成 handoff（交回主人自己完成）`,
        });
      }
    }
  });

export const playbookSchema = z
  .object({
    id: idSchema,
    title: z.string().min(2).max(40),
    /** 匹配的事务类型（matter.kind）或关键词，用于自动套用 */
    kinds: z.array(z.string().min(1).max(20)).max(6).default([]),
    keywords: z.array(z.string().min(1).max(12)).max(12).default([]),
    needs: z.array(needSchema).max(5).default([]),
    steps: z.array(stepSchema).min(1).max(10),
    /** 给评测台用：至少一条示例对话，说明这个剧本在什么情况下该被用上 */
    example: z.string().max(120).optional(),
    version: z.number().int().min(1).default(1),
  })
  .superRefine((p, ctx) => {
    const seen = new Set<string>();
    for (const s of p.steps) {
      if (seen.has(s.id)) ctx.addIssue({ code: 'custom', message: `步骤 ID 重复：${s.id}` });
      seen.add(s.id);
    }
    const keys = new Set<string>();
    for (const n of p.needs) {
      if (keys.has(n.key)) ctx.addIssue({ code: 'custom', message: `needs 键重复：${n.key}` });
      keys.add(n.key);
      if (n.type === 'choice' && !n.choices?.length) {
        ctx.addIssue({ code: 'custom', message: `${n.key} 是 choice 类型，需要 choices` });
      }
    }
    // 占位符必须对应 needs 里声明过的键
    for (const s of p.steps) {
      for (const m of (s.hint ?? '').matchAll(/\{\{([a-z][a-z0-9_]*)\}\}/g)) {
        const name = m[1] ?? '';
        if (!keys.has(name) && !BUILTIN_VARS.has(name)) {
          ctx.addIssue({ code: 'custom', message: `步骤 ${s.id} 引用了未声明的 {{${name}}}` });
        }
      }
    }
    if (!p.steps.some((s) => s.kind === 'handoff' || s.kind === 'auto' || s.kind === 'decide' || s.kind === 'wait')) {
      ctx.addIssue({ code: 'custom', message: '至少需要一个步骤' });
    }
  });

/** 内置变量：事务标题、期限等，运行时填充。 */
export const BUILTIN_VARS = new Set(['title', 'detail', 'due', 'deadline', 'owner']);

export type Playbook = z.infer<typeof playbookSchema>;
export type PlaybookStep = z.infer<typeof stepSchema>;
export type PlaybookNeed = z.infer<typeof needSchema>;
