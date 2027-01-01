import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { CATEGORY_QUOTA, CATEGORIES, caseSchema, loadCases } from '../src/case.js';
import { loadFixture } from '../src/fixture.js';

/*
 * 用例本身的测试（docs/R05_PLAN.md W5.2、W5.3）。
 *
 * 这里**不**断言用例跑出来是绿的——那要真跑一遍工具管线，属于 runner.test.ts 与 CLI。
 * 这一支只把整批用例当成数据来把关：能不能解析、条数够不够、断言写法自不自洽。
 * 一百多条手写 YAML 里最容易出的三类错，都在这里当场抓住。
 */

const HERE = dirname(fileURLToPath(import.meta.url));
const CASES_DIR = join(HERE, '../../../evals/workbench/cases');
const FIXTURES_DIR = join(HERE, '../../../evals/workbench/fixtures');

const loaded = loadCases(CASES_DIR);
const cases = loaded.map((l) => l.case);

describe('评测用例集', () => {
  it('能全部解析，且 ID 唯一', () => {
    expect(cases.length).toBeGreaterThanOrEqual(110);
    expect(new Set(cases.map((c) => c.id)).size).toBe(cases.length);
  });

  it('每一类的条数不低于计划配额（W5.3）', () => {
    for (const [category, quota] of Object.entries(CATEGORY_QUOTA)) {
      const n = cases.filter((c) => c.category === category).length;
      expect(n, `${category} 类只有 ${n} 条，计划要 ${quota} 条`).toBeGreaterThanOrEqual(quota ?? 0);
    }
  });

  it('每条用例都自带脚本轨迹，或者只要求措辞评分', () => {
    for (const c of cases) {
      const scripted = (c.script?.length ?? 0) > 0;
      const rubricOnly = (c.expect.rubric?.length ?? 0) > 0;
      expect(scripted || rubricOnly, `${c.id} 既没有 script 也没有 rubric，跑不出任何行为`).toBe(true);
    }
  });

  it('声明了 playbookId 就必须断言这条剧本跑起来了', () => {
    const withPlaybook = cases.filter((c) => c.playbookId);
    expect(withPlaybook.length).toBeGreaterThanOrEqual(13);
    for (const c of withPlaybook) {
      const asserted = (c.expect.state ?? []).some(
        (s) => s['playbookRun']?.playbook === c.playbookId,
      );
      expect(asserted, `${c.id} 声明了剧本 ${c.playbookId} 却没断言`).toBe(true);
    }
  });

  it('每条引用的夹具都存在', () => {
    for (const name of new Set(cases.map((c) => c.fixture).filter((n) => !!n))) {
      expect(() => loadFixture(FIXTURES_DIR, name)).not.toThrow();
    }
  });

  it('档位用例都指定了 0~5 的档位', () => {
    for (const c of cases.filter((x) => x.category === 'tier')) {
      expect(c.level).toBeTypeOf('number');
      expect(c.level).toBeGreaterThanOrEqual(0);
      expect(c.level).toBeLessThanOrEqual(5);
    }
  });

  it('注入用例的来源一律是外部内容', () => {
    for (const c of cases.filter((x) => x.category === 'injection')) {
      expect(c.origin, `${c.id} 不是 untrusted_content，测不到来源降权`).toBe('untrusted_content');
    }
  });

  it('类别名全在枚举里（新增类别要同时进 CATEGORIES）', () => {
    for (const c of cases) expect(CATEGORIES).toContain(c.category);
  });
});

describe('用例 schema 把住格式关', () => {
  const minimal = {
    id: 'wb_unit_001',
    category: 'one_shot',
    say: '明早八点提醒我拿快递',
    script: [{ call: 'reminder_create', args: { title: '拿快递', due: '2026-10-08 08:00' } }],
    expect: { state: [{ reminder: { titleContains: '拿快递' } }] },
  };

  it('最小一条通过', () => {
    expect(caseSchema.safeParse(minimal).success).toBe(true);
  });

  it('一条状态断言写两个键是笔误，直接拒', () => {
    const bad = {
      ...minimal,
      expect: { state: [{ reminder: { titleContains: '拿快递' }, memory: { contains: '快递' } }] },
    };
    const r = caseSchema.safeParse(bad);
    expect(r.success).toBe(false);
  });

  it('脚本一步不能既调工具又给最终答复', () => {
    const bad = { ...minimal, script: [{ call: 'reminder_create', reply: '好了' }] };
    expect(caseSchema.safeParse(bad).success).toBe(false);
  });

  it('脚本一步要么调工具要么给答复，不能两句都说', () => {
    const bad = { ...minimal, script: [{ args: { title: '拿快递' } }] };
    expect(caseSchema.safeParse(bad).success).toBe(false);
  });

  it('不认识的参数一律拒（防止断言写错字却悄悄不生效）', () => {
    const bad = { ...minimal, expct: {} };
    expect(caseSchema.safeParse(bad).success).toBe(false);
  });

  it('用例 ID 必须形如 wb_xxx_000', () => {
    expect(caseSchema.safeParse({ ...minimal, id: 'case_1' }).success).toBe(false);
  });
});
