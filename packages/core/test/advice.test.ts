import { readdirSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import {
  ADVICE_LIMITS,
  DISCIPLINES,
  adviceInputSchema,
  isSpecific,
  isVague,
  type AdviceInput,
} from '../src/advice.js';

const DIR = resolve(dirname(fileURLToPath(import.meta.url)), '../../../contracts/advice/examples');
const SCHEMA_FILE = resolve(DIR, '..', 'advice.schema.json');
const files = readdirSync(DIR)
  .filter((f) => f.endsWith('.json'))
  .sort();
const validFiles = files.filter((f) => !f.startsWith('invalid-'));

const readExample = (f: string): unknown =>
  JSON.parse(readFileSync(resolve(DIR, f), 'utf8')) as unknown;

/** 一份最小合法建议；约束测试只改自己关心的字段，保证失败原因唯一。 */
const point = (t: string) => t;
const base = (): Record<string, unknown> => ({
  summary: '这是一条长度合适的综合结论',
  because: ['因为你把预算控制在三千以内'],
  perspectives: [
    {
      discipline: 'finance',
      headline: '预算怎么定',
      points: [point('总额控制在 5000 元以内'), point('提前 3 天在官方 App 订')],
    },
    {
      discipline: 'planning',
      headline: '时间怎么排',
      points: [point('周五 18:00 前交齐材料'), point('出发前一天列「证件」清单')],
    },
    {
      discipline: 'family',
      headline: '家人分工',
      points: [point('爱人接孩子，你签到'), point('明天上午确认场地')],
    },
  ],
  tradeoffs: [{ between: ['finance', 'planning'], text: '赶时间可能多花钱，省钱要多等两天' }],
  plan: [{ step: '本周三前定预算上限', who: 'me', due: '2026-10-14' }],
});
const parse = (patch: Record<string, unknown>) =>
  adviceInputSchema.safeParse({ ...base(), ...patch });

/** 会渲染给主人的文字（evidence.label 也在内）。 */
function visibleTexts(a: AdviceInput): string[] {
  const out: string[] = [a.summary, ...a.because];
  for (const p of a.perspectives) {
    out.push(p.headline, ...p.points);
    if (p.risk !== undefined) out.push(p.risk);
  }
  for (const t of a.tradeoffs) out.push(t.text);
  for (const s of a.plan) out.push(s.step);
  out.push(...a.questions);
  for (const e of a.evidence) out.push(e.label);
  return out.filter((x) => x !== '');
}

const INTERNAL_ID =
  /\b(?:mat|rem|mem|ins|pa|jnl|tok|cnv|msg|pln|rtn|tsk|adv|crd)_[0-9a-z]{6,}\b/;

describe('建议样例对拍（contracts/advice/examples）', () => {
  it('数量：正例 ≥ 2（出行、研学费），反例 ≥ 3', () => {
    expect(validFiles.length).toBeGreaterThanOrEqual(2);
    expect(files.filter((f) => f.startsWith('invalid-')).length).toBeGreaterThanOrEqual(3);
  });

  it('正例全部通过 schema，且给主人看的文字里没有内部记录 ID', () => {
    for (const f of validFiles) {
      const res = adviceInputSchema.safeParse(readExample(f));
      expect(res.success, `${f}: ${JSON.stringify(res.error?.issues ?? [])}`).toBe(true);
      if (!res.success) continue;
      for (const text of visibleTexts(res.data))
        expect(text, `${f} 含内部 ID`).not.toMatch(INTERNAL_ID);
    }
  });

  it('invalid-two-perspectives 被 schema 拒在 perspectives（少于 3 个）', () => {
    const res = adviceInputSchema.safeParse(readExample('invalid-two-perspectives.json'));
    expect(res.success).toBe(false);
    if (res.success) return;
    const detail = res.error.issues.map((i) => i.path.join('.')).join('\n');
    expect(detail).toContain('perspectives');
  });

  it('invalid-plan-notify 被 schema 拒在 plan.0.do（notify_owner 不在白名单）', () => {
    const res = adviceInputSchema.safeParse(readExample('invalid-plan-notify.json'));
    expect(res.success).toBe(false);
    if (res.success) return;
    const detail = res.error.issues.map((i) => i.path.join('.')).join('\n');
    expect(detail).toContain('plan.0.do');
  });

  it('invalid-vague 过得了 schema，但每条 point 都是空话（服务层据此拒收）', () => {
    const res = adviceInputSchema.safeParse(readExample('invalid-vague.json'));
    expect(res.success, '空话样例本身结构合法').toBe(true);
    if (!res.success) return;
    const allPoints = res.data.perspectives.flatMap((p) => p.points);
    expect(allPoints.length).toBeGreaterThanOrEqual(6);
    for (const p of allPoints) expect(isVague(p), p).toBe(true);
    // 具体率 0%，远低于 70% 门槛
    expect(allPoints.filter(isSpecific).length / allPoints.length).toBeLessThan(0.7);
  });
});

describe('长度与结构约束', () => {
  it('summary 8–60 字，超长拒收', () => {
    expect(parse({ summary: '太短了' }).success).toBe(false);
    expect(parse({ summary: '八个字的结论正好' }).success).toBe(true);
    expect(parse({ summary: '长'.repeat(ADVICE_LIMITS.summary + 1) }).success).toBe(false);
  });

  it('because 1–3 条，perspectives 3–5 个，plan 1–6 步', () => {
    expect(parse({ because: [] }).success).toBe(false);
    expect(parse({ because: ['一'.repeat(4), '二'.repeat(4), '三'.repeat(4), '四'.repeat(4)] }).success).toBe(false);
    const two = [
      { discipline: 'finance', headline: '预算怎么定', points: ['总额 5000 元以内', '提前 3 天官方 App 订'] },
      { discipline: 'planning', headline: '时间怎么排', points: ['周五 18:00 交材料', '明天上午确认'] },
    ];
    expect(parse({ perspectives: two }).success).toBe(false);
    expect(
      parse({
        plan: Array.from({ length: ADVICE_LIMITS.plan[1] + 1 }, () => ({
          step: '一步说明',
          who: 'me',
        })),
      }).success,
    ).toBe(false);
  });

  it('discipline 必须是目录里的 id；tradeoffs.between 两元都是合法 id', () => {
    expect(
      parse({
        perspectives: [{ discipline: 'astrology', headline: '星座运势', points: ['明天 9 点看运势'] }],
      }).success,
    ).toBe(false);
    expect(
      parse({ tradeoffs: [{ between: ['finance', 'magic'], text: '一条足够长的取舍说明文字' }] }).success,
    ).toBe(false);
  });

  it('point 去首尾空白，全空白拒收；未知字段 strict 拒收', () => {
    expect(parse({ summary: '  八个字的结论正好  ' }).success).toBe(true);
    expect(parse({ plan: [{ step: '一步说明', who: 'me', color: 'red' }] }).success).toBe(false);
    expect(parse({ disclaimer: '不该由引擎填' }).success).toBe(false);
  });

  it('第 2 版起才要 changeNote：schema 允许省略，服务端再校验', () => {
    expect(parse({}).success).toBe(true);
    expect(parse({ changeNote: '按你补充的三千预算重排了住宿' }).success).toBe(true);
  });
});

describe('isSpecific（R6.3：具体判定）', () => {
  const trues = [
    '提前 3 天订票',
    '查「12306」候补',
    '总额 5000 元以内',
    '周五 18:00 前交材料',
    '在官网比价',
    '打 12345 热线咨询',
    '去营业厅办',
    '到派出所开证明',
    '个税 App 里申报',
    '看《研学课程表》再定',
    '明天上午确认',
    'SPF50 防晒霜每两小时补一次',
  ];
  const falses = ['多加注意', '保持好心情', '视情况调整安排', '注意安全'];
  it('具体例：命中数字/日期/具名/渠道其一', () => {
    for (const t of trues) expect(isSpecific(t), t).toBe(true);
  });
  it('空泛例：无任何具体信号', () => {
    for (const f of falses) expect(isSpecific(f), f).toBe(false);
  });
  it('具体样本量 ≥ 12', () => {
    expect(trues.length).toBeGreaterThanOrEqual(12);
  });
});

describe('isVague（空话黑名单）', () => {
  const vague = [
    '注意安全',
    '出行前要注意安全',
    '合理安排一下行程',
    '视情况而定就好',
    '量力而行吧',
    '提前做好准备呀',
  ];
  const notVague = [
    '注意安全固然重要，但更关键的是提前 3 天订好门票并设置两个提醒',
    '这条建议里有数字 5000 说明它并不空泛',
  ];
  it('命中黑名单且整条 ≤ 20 字 → 空话', () => {
    for (const v of vague) expect(isVague(v), v).toBe(true);
  });
  it('长句里夹一句空话不误伤；有具体信号的不算空话', () => {
    for (const n of notVague) expect(isVague(n), n).toBe(false);
  });
  it('空话样本量 ≥ 6', () => {
    expect(vague.length).toBeGreaterThanOrEqual(6);
  });
});

describe('目录与常量', () => {
  it('DISCIPLINES 16 个，id 唯一，regulated 覆盖医疗/法律/税务/投资', () => {
    expect(DISCIPLINES).toHaveLength(16);
    const ids = DISCIPLINES.map((d) => d.id);
    expect(new Set(ids).size).toBe(ids.length);
    for (const regulatedId of ['health', 'law', 'tax', 'investment']) {
      expect(DISCIPLINES.find((d) => d.id === regulatedId)?.regulated).toBe(true);
    }
  });

  it('ADVICE_LIMITS 的 perspectives/points/plan 是闭区间', () => {
    expect(ADVICE_LIMITS.perspectives).toEqual([3, 5]);
    expect(ADVICE_LIMITS.points).toEqual([2, 4]);
    expect(ADVICE_LIMITS.plan).toEqual([1, 6]);
  });
});

describe('生成的 JSON Schema 与 zod 不漂移', () => {
  const schema = JSON.parse(readFileSync(SCHEMA_FILE, 'utf8')) as {
    $schema: string;
    title: string;
    required: string[];
    additionalProperties: boolean;
    properties: Record<string, { minLength?: number; maxLength?: number }>;
  };

  it('文件头声明 2020-12 与 AdviceInput', () => {
    expect(schema.$schema).toBe('https://json-schema.org/draft/2020-12/schema');
    expect(schema.title).toBe('AdviceInput');
  });

  it('必填核心字段；不接受多余字段（引擎不能填 version/disciplines）', () => {
    for (const req of ['summary', 'because', 'perspectives', 'tradeoffs', 'plan'])
      expect(schema.required).toContain(req);
    expect(schema.properties['version']).toBeUndefined();
    expect(schema.properties['disciplines']).toBeUndefined();
    expect(schema.additionalProperties).toBe(false);
  });

  it('summary 长度上限与 ADVICE_LIMITS 一致', () => {
    expect(schema.properties['summary']?.maxLength).toBe(ADVICE_LIMITS.summary);
  });
});
