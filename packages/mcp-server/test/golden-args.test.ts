import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { z } from 'zod';
import { matterCreate } from '../src/tools/butler.js';
import { memorySave } from '../src/tools/memory.js';
import { reminderCreate } from '../src/tools/reminder.js';

/*
 * 离线/在线参数校验一致性（docs/R05_PLAN.md W11.3，Property 8）。
 *
 * contracts/tools/golden-args.json 是同一批 (工具, 参数, 该不该通过)，
 * 服务端这边用**真正的 zod schema** 判，手机那边用 ToolSchemas.kt 手写的最小集合判，
 * 两边各自读同一个文件、各自断言。任何一端改了规矩，另一端的测试就会红。
 *
 * 注意：zod 默认不是 strict，多余的键会被丢掉而不是报错 —— Kotlin 侧同样放过，
 * 所以 JSON 里「带未知字段」的那几条 valid 都是 true，这是刻意的，别当漏洞修掉。
 */

const tools: Record<string, z.ZodTypeAny> = {
  reminder_create: z.object(reminderCreate.input),
  memory_save: z.object(memorySave.input),
  matter_create: z.object(matterCreate.input),
};

type Golden = { tool: string; args: Record<string, unknown>; valid: boolean };

const file = resolve(import.meta.dirname, '../../../contracts/tools/golden-args.json');
const cases = JSON.parse(readFileSync(file, 'utf8')) as Golden[];

describe('golden-args：服务端 schema 与手机离线校验同结论', () => {
  it('样例表能读到，且三个工具的 schema 都在', () => {
    expect(cases.length).toBeGreaterThan(20);
    expect(Object.keys(tools)).toEqual(['reminder_create', 'memory_save', 'matter_create']);
  });

  for (const c of cases) {
    it(`${c.tool} ${JSON.stringify(c.args)} → ${c.valid ? '通过' : '拒绝'}`, () => {
      const schema = tools[c.tool];
      expect(schema).toBeDefined();
      expect(schema.safeParse(c.args).success).toBe(c.valid);
    });
  }
});
