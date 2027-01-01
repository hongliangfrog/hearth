import { readFileSync } from 'node:fs';
import { parse as parseYaml } from 'yaml';
import { z } from 'zod';
import { HearthError } from '@hearth/core';
import { CAPABILITIES } from './capabilities.js';

/*
 * 目标宪章（docs/BUTLER_VISION.md 2.3）：管家的“灵魂文件”。
 * 属于家庭，与任何模型或智能体框架无关；换模型、换框架、换手机都原样保留。
 */

export const TIERS = ['focus', 'watch', 'dormant'] as const;
export type Tier = (typeof TIERS)[number];

export const AUTONOMY = ['auto', 'suggest', 'human'] as const;
export type Autonomy = (typeof AUTONOMY)[number];

export const DOMAINS = [
  'money',
  'health',
  'time',
  'energy',
  'info',
  'kids',
  'family',
  'home',
  'safety',
  'growth',
] as const;
export type Domain = (typeof DOMAINS)[number];

export const DOMAIN_LABEL: Record<Domain, string> = {
  money: '金钱',
  health: '健康',
  time: '时间',
  energy: '精力',
  info: '信息',
  kids: '孩子',
  family: '家庭关系',
  home: '居家',
  safety: '安全',
  growth: '个人成长',
};

const idSchema = z.string().regex(/^[a-z][a-z0-9_]*(\.[a-z0-9_]+)*$/, '目标 id 形如 money.bills');

export const goalSchema = z.object({
  id: idSchema,
  title: z.string().min(2).max(80),
  why: z.string().max(300).optional(),
  domain: z.enum(DOMAINS),
  /** 家里谁主要关心：成员名，或 household 表示全家 */
  owner: z.string().default('household'),
  tier: z.enum(TIERS).default('watch'),
  /** 管家会主动做什么（给人看，也注入上下文） */
  does: z.array(z.string().max(120)).default([]),
  /** 衡量方式（自由文本，第一版不自动计算） */
  measures: z.array(z.string().max(120)).default([]),
  /** 依赖的信息来源（见 capabilities.ts 的 SOURCES） */
  sources: z.array(z.string()).default([]),
  /** 需要的能力（见 capabilities.ts 的 CAPABILITIES）；不满足时目标自动视为休眠 */
  requires: z.array(z.string()).default([]),
  /**
   * 目标关联规则：哪些事务类型、账目类别、关键词与这个目标有关。
   * 主动引擎与上下文引擎据此判断“这条信息和哪个目标有关”。
   */
  links: z
    .object({
      matterKinds: z.array(z.string()).default([]),
      spendCategories: z.array(z.string()).default([]),
      keywords: z.array(z.string()).default([]),
    })
    .default({}),
  /** 各类动作的自主程度，未列出的动作按 suggest 处理 */
  autonomy: z.record(z.enum(AUTONOMY)).default({}),
  report: z
    .object({
      cadence: z.enum(['none', 'daily', 'weekly', 'monthly']).default('weekly'),
      immediate: z.array(z.string().max(120)).default([]),
    })
    .default({}),
});

export type Goal = z.infer<typeof goalSchema>;

export const charterSchema = z
  .object({
    version: z.literal(1),
    /** 同一时间的重点目标上限（BUTLER_VISION 2.4），超出时启动失败并提示 */
    maxFocus: z.number().int().min(1).max(10).default(5),
    goals: z.array(goalSchema).min(1),
  })
  .superRefine((c, ctx) => {
    const seen = new Set<string>();
    for (const [i, g] of c.goals.entries()) {
      if (seen.has(g.id))
        ctx.addIssue({
          code: 'custom',
          path: ['goals', i, 'id'],
          message: `目标 id 重复：${g.id}`,
        });
      seen.add(g.id);
      for (const r of g.requires) {
        if (!(r in CAPABILITIES)) {
          ctx.addIssue({
            code: 'custom',
            path: ['goals', i, 'requires'],
            message: `未知能力：${r}`,
          });
        }
      }
    }
  });

export type Charter = z.infer<typeof charterSchema>;

/** 读取并校验目标宪章。 */
export function loadCharter(path: string): Charter {
  let raw: string;
  try {
    raw = readFileSync(path, 'utf8');
  } catch (err) {
    throw new HearthError('charter_not_found', `无法读取目标宪章：${path}`, 500, { cause: err });
  }
  return parseCharter(raw, path);
}

export function parseCharter(raw: string, name = 'goals.yaml'): Charter {
  const result = charterSchema.safeParse(parseYaml(raw));
  if (!result.success) {
    const issues = result.error.issues
      .map((i) => `  - ${i.path.join('.') || '(根)'}：${i.message}`)
      .join('\n');
    throw new HearthError('charter_invalid', `目标宪章 ${name} 校验失败：\n${issues}`, 500);
  }
  return result.data;
}
