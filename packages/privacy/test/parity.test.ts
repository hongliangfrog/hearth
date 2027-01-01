import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { CloudMask, RULES, classifyText, maskForCloud, scrubSecrets } from '../src/index.js';

/**
 * X4 三边对拍（hearthd 一端）：ai_app/contracts/privacy/{rules,cases}.json 是工作区 contracts/ 的副本。
 * 手机：PrivacyGuardParityTest.kt；ai_faminy_llm：tests/test_hearth_rules_parity.py。
 */
const dir = resolve(import.meta.dirname, '../../../contracts/privacy');
const rules = JSON.parse(readFileSync(resolve(dir, 'rules.json'), 'utf8')) as {
  rules: { id: string; level: string; pattern: string; flags?: string; cloud_pattern?: string; egress: { home: string; cloud: string } }[];
};
const cases = JSON.parse(readFileSync(resolve(dir, 'cases.json'), 'utf8')) as {
  cases: { id: string; text: string; expect: { level: string; hits: string[]; scrubbed: string; cloud: string } }[];
};

describe('X4 规则与 rules.json 一致', () => {
  it('id、级别、正则、flags、出口策略、顺序', () => {
    expect(RULES.map((r) => r.id)).toEqual(rules.rules.map((r) => r.id));
    for (const [i, r] of rules.rules.entries()) {
      const mine = RULES[i]!;
      expect(mine.level, r.id).toBe(r.level);
      expect(mine.pattern.source, r.id).toBe(new RegExp(r.pattern).source);
      expect(mine.pattern.flags, r.id).toBe(r.flags ?? 'g');
      expect(mine.egress, r.id).toEqual(r.egress);
      expect(mine.cloudPattern?.source, r.id).toBe(r.cloud_pattern ? new RegExp(r.cloud_pattern).source : undefined);
    }
  });
});

describe('X4 cases.json 对拍', () => {
  it('至少 40 条', () => expect(cases.cases.length).toBeGreaterThanOrEqual(40));
  for (const c of cases.cases) {
    it(c.id, () => {
      const { level, hits } = classifyText(c.text);
      expect({ level, hits, scrubbed: scrubSecrets(c.text), cloud: maskForCloud(c.text) }).toEqual(c.expect);
    });
  }
  it('记号能原样换回', () => {
    const cm = new CloudMask();
    const src = '李四13800005678、王五13900005678，到幸福路88号3栋';
    expect(cm.unmask(maskForCloud(src, cm))).toBe(src);
  });
});
