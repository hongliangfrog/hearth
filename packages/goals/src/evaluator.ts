import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { parse as parseYaml } from 'yaml';
import { z } from 'zod';
import { HearthError } from '@hearth/core';
import { CAPABILITIES } from './capabilities.js';

/*
 * 能力评测执行器（evals/capabilities/README.md）。
 * 与模型和智能体框架无关：只需要一个“给定系统提示和输入，返回文本”的函数。
 * 由 hearthd 注入走模型网关的实现，所以评测天然遵守隐私路由。
 */

const suiteSchema = z.object({
  capability: z.string().refine((c) => c in CAPABILITIES, '未知能力'),
  alias: z.string().default('hearth-local'),
  system: z.string().min(1),
  cases: z
    .array(
      z.object({
        input: z.string().min(1),
        expect: z.record(z.union([z.string(), z.number(), z.boolean(), z.null()])),
      }),
    )
    .min(1),
});

export type EvalSuite = z.infer<typeof suiteSchema>;

export type Complete = (alias: string, system: string, input: string) => Promise<string>;

export interface CaseResult {
  input: string;
  passed: boolean;
  /** 未通过的字段及原因 */
  failures: string[];
  output: string;
}

export interface SuiteResult {
  capability: string;
  score: number;
  passed: number;
  total: number;
  cases: CaseResult[];
}

export function loadSuites(dir: string, only?: string): EvalSuite[] {
  return readdirSync(dir)
    .filter((f) => f.endsWith('.yaml'))
    .map((f) => {
      const parsed = suiteSchema.safeParse(parseYaml(readFileSync(join(dir, f), 'utf8')));
      if (!parsed.success) {
        throw new HearthError(
          'eval_invalid',
          `评测集 ${f} 格式错误：${parsed.error.issues.map((i) => i.message).join('；')}`,
        );
      }
      return parsed.data;
    })
    .filter((s) => !only || s.capability === only);
}

export async function runSuite(suite: EvalSuite, complete: Complete): Promise<SuiteResult> {
  const cases: CaseResult[] = [];
  for (const c of suite.cases) {
    let output = '';
    try {
      output = await complete(suite.alias, suite.system, c.input);
    } catch (err) {
      cases.push({
        input: c.input,
        passed: false,
        failures: [`调用失败：${(err as Error).message}`],
        output: '',
      });
      continue;
    }
    const failures = check(extractJson(output), c.expect);
    cases.push({ input: c.input, passed: failures.length === 0, failures, output });
  }
  const passed = cases.filter((c) => c.passed).length;
  return {
    capability: suite.capability,
    score: passed / cases.length,
    passed,
    total: cases.length,
    cases,
  };
}

/** 从模型输出中取出 JSON 对象（兼容 ```json 代码块、前后多余文字、思考标签）。 */
export function extractJson(text: string): Record<string, unknown> | undefined {
  const cleaned = text.replace(/<think>[\s\S]*?<\/think>/g, '');
  const start = cleaned.indexOf('{');
  const end = cleaned.lastIndexOf('}');
  if (start < 0 || end <= start) return undefined;
  try {
    return JSON.parse(cleaned.slice(start, end + 1)) as Record<string, unknown>;
  } catch {
    return undefined;
  }
}

/** 字段检查：支持 a.b 路径；字符串为包含匹配；null 要求为空。 */
export function check(
  actual: Record<string, unknown> | undefined,
  expect: Record<string, unknown>,
): string[] {
  if (!actual) return ['输出不是 JSON'];
  const failures: string[] = [];
  for (const [path, want] of Object.entries(expect)) {
    const got = path
      .split('.')
      .reduce<unknown>(
        (o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined),
        actual,
      );
    if (want === null) {
      if (got !== null && got !== undefined && got !== '' && got !== 'null')
        failures.push(`${path} 应为空，实际为 ${JSON.stringify(got)}`);
    } else if (typeof want === 'string') {
      if (typeof got !== 'string' || !got.includes(want))
        failures.push(`${path} 应包含 “${want}”，实际为 ${JSON.stringify(got)}`);
    } else if (got !== want) {
      failures.push(`${path} 应为 ${JSON.stringify(want)}，实际为 ${JSON.stringify(got)}`);
    }
  }
  return failures;
}
