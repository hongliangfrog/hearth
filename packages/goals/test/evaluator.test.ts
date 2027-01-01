import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { check, extractJson, loadSuites, runSuite } from '../src/evaluator.js';

describe('能力评测', () => {
  it('仓库中的评测集格式都正确', () => {
    const suites = loadSuites(resolve(import.meta.dirname, '../../../evals/capabilities'));
    expect(suites.map((s) => s.capability).sort()).toEqual([
      'extract.freeform',
      'summarize.weekly',
      'tool.call',
    ]);
  });

  it('从模型输出中提取 JSON（兼容思考标签与代码块）', () => {
    expect(extractJson('<think>嗯</think>```json\n{"a":1}\n```')).toEqual({ a: 1 });
    expect(extractJson('没有 JSON')).toBeUndefined();
  });

  it('字段检查：路径、包含匹配、null', () => {
    expect(
      check(
        { tool: 'reminder_create', args: { title: '交物业费' } },
        { tool: 'reminder_create', 'args.title': '物业费' },
      ),
    ).toEqual([]);
    expect(check({ tool: null }, { tool: null })).toEqual([]);
    expect(check({ tool: 'x' }, { tool: null })).toHaveLength(1);
  });

  it('得分为通过用例的比例', async () => {
    const r = await runSuite(
      {
        capability: 'tool.call',
        alias: 'hearth-local',
        system: 's',
        cases: [
          { input: 'a', expect: { ok: true } },
          { input: 'b', expect: { ok: true } },
        ],
      },
      async (_a, _s, input) => (input === 'a' ? '{"ok":true}' : '{"ok":false}'),
    );
    expect(r).toMatchObject({ score: 0.5, passed: 1, total: 2 });
  });
});
