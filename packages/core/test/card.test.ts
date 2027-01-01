import { readdirSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import {
  CARD_LIMITS,
  CARD_TOOL_WHITELIST,
  PRESENTATION_RULES,
  cardInputSchema,
  type CardInput,
} from '../src/card.js';

const DIR = resolve(dirname(fileURLToPath(import.meta.url)), '../../../contracts/cards/examples');
const SCHEMA_FILE = resolve(DIR, '..', 'card.schema.json');
const files = readdirSync(DIR)
  .filter((f) => f.endsWith('.json'))
  .sort();
const validFiles = files.filter((f) => !f.startsWith('invalid-'));
const invalidFiles = files.filter((f) => f.startsWith('invalid-'));

const readExample = (f: string): unknown =>
  JSON.parse(readFileSync(resolve(DIR, f), 'utf8')) as unknown;

/** 一份最小合法卡；各条约束测试只改自己关心的字段，保证失败原因唯一。 */
const base = (): Record<string, unknown> => ({
  topic: 'test.2026-10',
  tag: { period: 'today', label: '测试', icon: 'clock' },
  headline: '这是一条长度合适的结论',
});
const parse = (patch: Record<string, unknown>) =>
  cardInputSchema.safeParse({ ...base(), ...patch });

const rowsBlock = (n: number) => ({
  type: 'rows',
  rows: Array.from({ length: n }, (_, i) => ({
    label: `第${i + 1}项`,
    text: '一行不超过四十个字的说明',
  })),
});
const toolAction = (name: string) => ({
  label: '按这个',
  style: 'primary',
  do: { kind: 'tool', name, args: { title: '一件事', due: '2026-10-11 09:00' } },
});

/** 内部记录 ID：出现在给主人看的文字里就是事故（R3.1）。 */
const INTERNAL_ID =
  /\b(?:mat|rem|mem|ins|pa|jnl|tok|cnv|msg|pln|rtn|tsk|ndg|dmo|trt|rev|mdb|mdi|obs|snt|swk|srn|cmd|sig|mev|txn|fb|afb|trc|mbr|hh|pbr|pbd|crd)_[0-9a-z]{6,}\b/;

/** 卡片里会渲染给主人的文字。`evidence.ref.id` 不在其中——它只是数据，永不显示。 */
function visibleTexts(card: CardInput): string[] {
  const out: string[] = [card.topic, card.tag.label, card.headline];
  if (card.detail !== undefined) out.push(card.detail);
  for (const b of card.blocks) {
    if (b.type === 'rows') for (const r of b.rows) out.push(r.label, r.text, r.chip?.text ?? '');
    else if (b.type === 'metrics') for (const m of b.items) out.push(m.label, m.value);
    else if (b.type === 'note') out.push(b.text);
    else out.push(b.caption, b.title, b.sub ?? '');
  }
  for (const a of card.actions) out.push(a.label);
  for (const e of card.evidence) out.push(e.label);
  return out.filter((s) => s !== '');
}

describe('卡片样例对拍（contracts/cards/examples）', () => {
  it('数量：≥8 个正例、≥3 个反例，五种块与六种按钮全覆盖', () => {
    expect(validFiles.length).toBeGreaterThanOrEqual(8);
    expect(invalidFiles.length).toBeGreaterThanOrEqual(3);
    expect(files.length).toBeGreaterThanOrEqual(11);
    const parsed = validFiles.map((f) => cardInputSchema.parse(readExample(f)));
    const blockTypes = new Set(parsed.flatMap((c) => c.blocks.map((b) => b.type)));
    expect([...blockTypes].sort()).toEqual(['focus', 'metrics', 'note', 'rows', 'status']);
    const actionKinds = new Set(parsed.flatMap((c) => c.actions.map((a) => a.do.kind)));
    expect([...actionKinds].sort()).toEqual(['ask', 'batch', 'deep', 'dismiss', 'open', 'tool']);
  });

  it('正例全部通过 schema', () => {
    for (const f of validFiles) {
      const res = cardInputSchema.safeParse(readExample(f));
      expect(res.success, `${f}: ${JSON.stringify(res.error?.issues ?? [])}`).toBe(true);
    }
  });

  it('invalid-* 全部被拒，且拒在该拒的字段上', () => {
    /** 文件名 → 失败详情里必须出现的标记（保证不是因为写错样例而“顺手”被拒）。 */
    const expected: Record<string, string> = {
      'invalid-headline-too-long.json': 'headline',
      'invalid-action-tool-not-whitelisted.json': 'actions.0.do',
      'invalid-rows-single.json': 'blocks.0.rows',
      'invalid-unknown-field.json': 'Unrecognized key',
    };
    for (const f of invalidFiles) {
      const res = cardInputSchema.safeParse(readExample(f));
      expect(res.success, `${f} 本该被拒`).toBe(false);
      const detail = res.success
        ? ''
        : res.error.issues.map((i) => `${i.path.join('.')}｜${i.message}`).join('\n');
      const token = expected[f];
      if (token) expect(detail, `${f} 拒得不对：\n${detail}`).toContain(token);
    }
  });

  it('正例给主人看的文字里没有一个内部记录 ID', () => {
    let idBearing = 0;
    for (const f of validFiles) {
      const card = cardInputSchema.parse(readExample(f));
      for (const text of visibleTexts(card))
        expect(text, `${f} 含内部 ID`).not.toMatch(INTERNAL_ID);
      if (card.evidence.some((e) => e.ref?.id !== undefined)) idBearing += 1;
    }
    // 反证：样例里确实带了 ref.id（evidence 是数据，不渲染），上面那条断言不是空跑。
    expect(idBearing).toBeGreaterThanOrEqual(2);
  });

  it('正例都满足四要素：有结论、有依据、至少一个按钮', () => {
    for (const f of validFiles) {
      const card = cardInputSchema.parse(readExample(f));
      expect(card.headline.length).toBeGreaterThanOrEqual(CARD_LIMITS.headline[0]);
      expect(card.evidence.length, `${f} 缺依据`).toBeGreaterThanOrEqual(1);
      expect(card.actions.length, `${f} 缺按钮`).toBeGreaterThanOrEqual(1);
    }
  });
});

describe('长度与结构约束', () => {
  it('headline 4–40 字（超长拒收，不截断）', () => {
    expect(parse({ headline: '三个字' }).success).toBe(false);
    expect(parse({ headline: '四个字正好' }).success).toBe(true);
    expect(parse({ headline: '长'.repeat(CARD_LIMITS.headline[1] + 1) }).success).toBe(false);
  });

  it('detail ≤120 字', () => {
    expect(parse({ detail: '明'.repeat(CARD_LIMITS.detail + 1) }).success).toBe(false);
    expect(parse({ detail: '明'.repeat(CARD_LIMITS.detail) }).success).toBe(true);
  });

  it('去首尾空白；全空白视为空', () => {
    const res = parse({ headline: '  这是一条长度合适的结论  ' });
    expect(res.success).toBe(true);
    if (res.success) expect(res.data.headline).toBe('这是一条长度合适的结论');
    expect(parse({ headline: '   　 ' }).success).toBe(false);
  });

  it('blocks ≤3 个，rows 2–6 行，metrics 2–4 格', () => {
    const one = rowsBlock(1);
    expect(parse({ blocks: [one] }).success).toBe(false);
    expect(parse({ blocks: Array.from({ length: 4 }, () => rowsBlock(2)) }).success).toBe(false);
    expect(parse({ blocks: [rowsBlock(2), rowsBlock(6)] }).success).toBe(true);
    const metric = (n: number) => ({
      type: 'metrics',
      items: Array.from({ length: n }, (_, i) => ({ label: `项${i + 1}`, value: '12 元' })),
    });
    expect(parse({ blocks: [metric(1)] }).success).toBe(false);
    expect(parse({ blocks: [metric(5)] }).success).toBe(false);
  });

  it('actions ≤2，label 2–16 字，batch ≤6 项', () => {
    expect(
      parse({ actions: [toolAction('reminder_create'), toolAction('memory_save')] }).success,
    ).toBe(true);
    expect(
      parse({
        actions: [
          toolAction('reminder_create'),
          toolAction('memory_save'),
          toolAction('matter_create'),
        ],
      }).success,
    ).toBe(false);
    expect(parse({ actions: [{ ...toolAction('reminder_create'), label: '按' }] }).success).toBe(
      false,
    );
    const item = {
      kind: 'tool',
      name: 'reminder_create',
      args: { title: 'a', due: '2026-10-11 09:00' },
    };
    const batch = (n: number) => [
      { label: '一次排好', do: { kind: 'batch', items: Array.from({ length: n }, () => item) } },
    ];
    expect(parse({ actions: batch(CARD_LIMITS.batch) }).success).toBe(true);
    expect(parse({ actions: batch(CARD_LIMITS.batch + 1) }).success).toBe(false);
  });

  it('evidence ≤5 条，ref.url 必须 https', () => {
    const e = { label: '依据', at: '2026-10-09' };
    expect(parse({ evidence: Array.from({ length: 6 }, () => e) }).success).toBe(false);
    expect(parse({ evidence: [{ ...e, ref: { kind: 'web', url: 'http://a.cn/' } }] }).success).toBe(
      false,
    );
    expect(
      parse({ evidence: [{ ...e, ref: { kind: 'web', url: 'https://a.cn/' } }] }).success,
    ).toBe(true);
  });

  it('topic 只能小写、3–64 字符、允许 _ . : -', () => {
    for (const bad of ['ab', 'Window.x', '-lead', '带中文', 'has space', 'a/b']) {
      expect(parse({ topic: bad }).success, bad).toBe(false);
    }
    expect(parse({ topic: 'a_b' }).success).toBe(true);
    expect(parse({ topic: 'trip.2026-11:cheap' }).success).toBe(true);
  });

  it('未知块类型、未知字段、缺 tag 都拒（strict）', () => {
    expect(parse({ blocks: [{ type: 'table', rows: [] }] }).success).toBe(false);
    expect(parse({ color: '#fff' }).success).toBe(false);
    expect(parse({ tag: { period: 'today', label: '测试' } }).success).toBe(false);
    expect(
      parse({ tag: { period: 'today', label: '测试', icon: 'clock', extra: 1 } }).success,
    ).toBe(false);
  });

  it('按钮工具白名单：8 个进，其余一律拒', () => {
    for (const name of CARD_TOOL_WHITELIST)
      expect(parse({ actions: [toolAction(name)] }).success, name).toBe(true);
    for (const name of [
      'notify_owner',
      'reminder_delete',
      'memory_delete',
      'device_sms_send',
      'payment_pay',
    ]) {
      expect(parse({ actions: [toolAction(name)] }).success, name).toBe(false);
    }
  });

  it('dismiss 的 mute 与 open 的 target 都是封闭枚举', () => {
    for (const mute of ['topic', '24h', 'until_change']) {
      expect(
        parse({ actions: [{ label: '先不看', do: { kind: 'dismiss', mute } }] }).success,
        mute,
      ).toBe(true);
    }
    expect(
      parse({ actions: [{ label: '先不看', do: { kind: 'dismiss', mute: 'forever' } }] }).success,
    ).toBe(false);
    for (const target of ['matter', 'reminder', 'memory', 'money', 'calendar']) {
      expect(
        parse({ actions: [{ label: '打开看看', do: { kind: 'open', target } }] }).success,
        target,
      ).toBe(true);
    }
    expect(
      parse({ actions: [{ label: '打开看看', do: { kind: 'open', target: 'settings' } }] }).success,
    ).toBe(false);
    expect(
      parse({ actions: [{ label: '去付款', do: { kind: 'pay', target: 'matter' } }] }).success,
    ).toBe(false);
  });

  it('tone / priority / 数组字段的默认值', () => {
    const res = parse({});
    expect(res.success).toBe(true);
    if (!res.success) return;
    expect(res.data.tone).toBe('blue');
    expect(res.data.priority).toBe(0.5);
    expect(res.data.blocks).toEqual([]);
    expect(res.data.actions).toEqual([]);
    expect(res.data.evidence).toEqual([]);
    expect(parse({ priority: 1.2 }).success).toBe(false);
    expect(parse({ tone: 'pink' }).success).toBe(false);
  });

  it('时间胶囊 urgency 默认 normal，at 必须是带时区的 ISO 时刻', () => {
    const withChip = (chip: Record<string, unknown>) =>
      parse({
        blocks: [
          {
            type: 'rows',
            rows: [
              { label: '周一', text: '一行说明', chip },
              { label: '周二', text: '另一行说明' },
            ],
          },
        ],
      });
    const res = withChip({ text: '17:00' });
    expect(res.success).toBe(true);
    const block = res.success ? res.data.blocks[0] : undefined;
    expect(block?.type === 'rows' ? block.rows[0].chip?.urgency : undefined).toBe('normal');
    expect(withChip({ text: '17:00', at: '2026-10-12 08:00' }).success).toBe(false);
    expect(withChip({ text: '17:00', at: '2026-10-12T08:00:00Z' }).success).toBe(true);
  });
});

describe('常量与呈现规则', () => {
  it('白名单恰好 8 个，且不含任何硬限制类工具', () => {
    expect(CARD_TOOL_WHITELIST).toHaveLength(8);
    for (const banned of ['delete', 'notify', 'payment', 'device_', 'send']) {
      for (const name of CARD_TOOL_WHITELIST) expect(name.toLowerCase()).not.toContain(banned);
    }
  });

  it('PRESENTATION_RULES 说清了出卡条件、四要素与不写编号', () => {
    expect(PRESENTATION_RULES).toContain('card_present');
    expect(PRESENTATION_RULES).toContain('evidence');
    expect(PRESENTATION_RULES).toContain('记录编号');
    expect(PRESENTATION_RULES.split('\n')).toHaveLength(5);
  });
});

describe('生成的 JSON Schema 与 zod 不漂移', () => {
  const schema = JSON.parse(readFileSync(SCHEMA_FILE, 'utf8')) as {
    $schema: string;
    title: string;
    required: string[];
    additionalProperties: boolean;
    properties: Record<string, Record<string, unknown>>;
  };

  it('文件头声明了 2020-12 与来源', () => {
    expect(schema.$schema).toBe('https://json-schema.org/draft/2020-12/schema');
    expect(schema.title).toBe('CardInput');
  });

  it('必填三件：topic / tag / headline；不接受多余字段', () => {
    expect(schema.required).toEqual(['topic', 'tag', 'headline']);
    expect(schema.additionalProperties).toBe(false);
  });

  it('白名单与长度上限和 CARD_LIMITS / CARD_TOOL_WHITELIST 一致', () => {
    const headline = schema.properties['headline'] as { minLength: number; maxLength: number };
    expect([headline.minLength, headline.maxLength]).toEqual(CARD_LIMITS.headline);
    const actions = schema.properties['actions'] as {
      maxItems: number;
      items: {
        properties: { do: { anyOf: Array<{ properties?: { name?: { enum?: string[] } } }> } };
      };
    };
    expect(actions.maxItems).toBe(CARD_LIMITS.actions);
    const names = actions.items.properties.do.anyOf[0]?.properties?.name?.enum ?? [];
    expect(names).toEqual([...CARD_TOOL_WHITELIST]);
    const blocks = schema.properties['blocks'] as { maxItems: number; items: { anyOf: unknown[] } };
    expect(blocks.maxItems).toBe(CARD_LIMITS.blocks);
    expect(blocks.items.anyOf).toHaveLength(5);
  });
});
