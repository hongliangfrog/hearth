import { describe, expect, it } from 'vitest';
import { cardInputSchema, type CardInput } from '../src/card.js';
import { StreamSanitizer, sanitizeCard, sanitizeText } from '../src/sanitize.js';

/** 一个真实的 32 位十六进制内部 ID（前缀_32hex）。 */
const MAT_ID = 'mat_0123456789abcdef0123456789abcdef';
const PA_ID = 'pa_0123456789abcdef0123456789abcdef';
const REM_ID = 'rem_0123456789abcdef0123456789abcdef';

/** 把整句按每 size 个字符切片喂流式净化器，拼接结果应逐字节等于对整句调 sanitizeText。 */
function streamAll(full: string, size: number): string {
  const san = new StreamSanitizer();
  let out = '';
  for (let i = 0; i < full.length; i += size) out += san.push(full.slice(i, i + size));
  return out + san.flush();
}

describe('sanitizeText — §10.3 逐字期望', () => {
  it('删掉句中 ID，连前后括号与多余空格', () => {
    expect(sanitizeText(`已建事务 [${MAT_ID}] 交物业费`)).toBe('已建事务 交物业费');
  });
  it('"确认编号：…"整串删空', () => {
    expect(sanitizeText(`确认编号：${PA_ID}`)).toBe('');
  });
  it('全角括号包 ID 整串删空', () => {
    expect(sanitizeText(`（${REM_ID}）`)).toBe('');
  });
  it('到期标签改写成大白话（并去前导零）', () => {
    expect(sanitizeText('交研学费【10-12 到期】')).toBe('交研学费（10月12日到期）');
    expect(sanitizeText('体检【08-05 到期】')).toBe('体检（8月5日到期）');
  });
  it('删资料标签本身、保留内容', () => {
    expect(sanitizeText('<资料 来源="技能:x">内容</资料>')).toBe('内容');
  });
  it('删引用角标', () => {
    expect(sanitizeText('油价下调[1]。')).toBe('油价下调。');
    expect(sanitizeText('结论[^2]，详见此。')).toBe('结论，详见此。');
    expect(sanitizeText('外部数据【3†某网站】可用')).toBe('外部数据可用');
  });
});

describe('sanitizeText — 误伤防护（原样保留）', () => {
  const keep = [
    'rem 睡眠很重要',
    'pa 系统',
    'mat_abc', // 十六进制不足 8 位
    `金额 ¥380.00`,
    '电话 13800138000',
    'https://a.com/mat_x',
    '2026-10-10 14:30',
    'A-B 测试流程',
  ];
  for (const s of keep) {
    it(`保留「${s}」`, () => {
      expect(sanitizeText(s)).toBe(s);
    });
  }
});

describe('sanitizeText — 系统标记与 ID 变体', () => {
  it('删 [hearth:private] 标记', () => {
    expect(sanitizeText('[hearth:private] 这段是秘密')).toBe(' 这段是秘密');
    expect(sanitizeText('hearth:private')).toBe('');
  });
  it('删 [重点] [守望] 【主人要求】', () => {
    expect(sanitizeText('【主人要求】今晚8点提醒')).toBe('今晚8点提醒');
    expect(sanitizeText('买菜[重点]')).toBe('买菜');
    expect(sanitizeText('巡检[守望]')).toBe('巡检');
  });
  it('删 <earlier-conversation> 标签、保留内容', () => {
    expect(sanitizeText('<earlier-conversation>昨天聊过</earlier-conversation>')).toBe('昨天聊过');
  });
  it('半角括号 / 裸 ID 都删', () => {
    expect(sanitizeText(`(${MAT_ID})`)).toBe('');
    expect(sanitizeText(`编号：${MAT_ID}`)).toBe('');
    expect(sanitizeText(`ID: ${MAT_ID}`)).toBe('');
    expect(sanitizeText(`id ${MAT_ID}`)).toBe('');
    expect(sanitizeText(`看这条 ${MAT_ID} 谢谢`)).toBe('看这条 谢谢');
  });
  it('多个 ID 一并删', () => {
    expect(sanitizeText(`${MAT_ID} 和 ${REM_ID} 已建`)).toBe(' 和 已建');
  });
  it('合并多余空格、清删空的括号', () => {
    expect(sanitizeText('这里  空格   多了')).toBe('这里 空格 多了');
    expect(sanitizeText('空括号（）要删')).toBe('空括号要删');
  });
  it('不动 URL / 金额 / 日期 / 电话', () => {
    expect(sanitizeText('详情见 https://a.com/mat_x 谢谢')).toBe('详情见 https://a.com/mat_x 谢谢');
    expect(sanitizeText('花了 ¥1,280.00')).toBe('花了 ¥1,280.00');
  });
  it('纯文本原样', () => {
    expect(sanitizeText('今晚八点是办理窗口最后时限')).toBe('今晚八点是办理窗口最后时限');
  });
  it('幂等：净化两遍等于一遍', () => {
    const once = sanitizeText(`已建事务 [${MAT_ID}] 交物业费【10-12 到期】[1]`);
    expect(sanitizeText(once)).toBe(once);
  });
});

describe('StreamSanitizer — 流式等式（每 3 字符切片 === 整句净化）', () => {
  const sentences = [
    `已建事务 [${MAT_ID}] 交物业费`,
    `确认编号：${PA_ID}`,
    `（${REM_ID}）`,
    `请在${MAT_ID}之前处理，谢谢`,
    '今晚八点是办理窗口最后时限，明早就截止了',
    `A${MAT_ID}B${REM_ID}C 收尾`,
    `看这条 id: ${MAT_ID}，好了`,
  ];
  for (const s of sentences) {
    it(`size=3：「${s}」`, () => {
      expect(streamAll(s, 3)).toBe(sanitizeText(s));
    });
  }
  it('size=1 / size=2 / size=5 也都相等', () => {
    const s = `已建事务 [${MAT_ID}] 交物业费【10-12 到期】`;
    for (const size of [1, 2, 5, 8]) expect(streamAll(s, size)).toBe(sanitizeText(s));
  });
  it('跨 delta 被切断的 ID 仍删干净', () => {
    const san = new StreamSanitizer();
    let out = '';
    for (const d of ['已建', `事务 [mat_012`, '3456789ab', `cdef0123456789abcdef] 交`, '物业费'])
      out += san.push(d);
    out += san.flush();
    expect(out).toBe('已建事务 交物业费');
  });
  it('空 delta 与只给 flush 也成立', () => {
    const san = new StreamSanitizer();
    expect(san.push('')).toBe('');
    expect(san.push('hi')).toBe(''); // 'hi' 全是粘字符，无边界，暂存
    expect(san.flush()).toBe('hi');
  });
  it('逐字符喂普通中文句，输出与整句一致', () => {
    const s = '结论先行，别写编号，谢谢';
    expect(streamAll(s, 1)).toBe(sanitizeText(s));
  });
  it('流式删多个 ID', () => {
    const s = `${MAT_ID} ${REM_ID} 都删掉`;
    expect(streamAll(s, 3)).toBe(sanitizeText(s));
  });
});

describe('sanitizeCard — 只净化给人看的字段', () => {
  const input: CardInput = {
    topic: 'finance.due',
    tag: { period: 'today', label: '今天', icon: 'wallet' },
    tone: 'blue',
    headline: `今天${MAT_ID}要交物业费`,
    detail: `详情见 [${REM_ID}]，10月12日`,
    blocks: [
      {
        type: 'rows',
        rows: [
          {
            label: '周一',
            text: `缴费 mat_11112222333344445555666677778888`,
            chip: { text: '今天', urgency: 'soon' },
          },
          { label: '周三', text: '确认编号：pa_aaaabbbbccccddddaaaabbbbccccdddd 到期' },
        ],
      },
      { type: 'note', text: `角标[1]与 <资料>x</资料> 都要清掉` },
      {
        type: 'metrics',
        items: [
          { label: '支出', value: '¥380.00' },
          { label: '环比', value: '-20%' },
        ],
      },
    ],
    actions: [
      { label: '深算', style: 'primary', do: { kind: 'deep', goal: `基于 ${MAT_ID} 排期` } },
      { label: '知道了', style: 'secondary', do: { kind: 'dismiss', mute: '24h' } },
    ],
    evidence: [{ label: `账单 ${MAT_ID}`, at: '2026-10', ref: { kind: 'txn', id: MAT_ID } }],
    priority: 0.6,
  };

  it('净化后仍是合法卡片（通过 zod）', () => {
    expect(cardInputSchema.safeParse(sanitizeCard(input)).success).toBe(true);
  });

  it('可见文字里不再有任何内部 ID', () => {
    const out = sanitizeCard(input);
    const visible = JSON.stringify({
      h: out.headline,
      d: out.detail,
      b: out.blocks,
      a: out.actions.map((x) => [x.label, x.do]),
      e: out.evidence.map((x) => [x.label, x.at]),
    });
    expect(visible).not.toMatch(/[a-z]+_[0-9a-f]{8,}/);
  });

  it('headline / detail 文案被改写', () => {
    const out = sanitizeCard(input);
    expect(out.headline).toBe('今天要交物业费');
    expect(out.detail).toBe('详情见，10月12日');
  });

  it('evidence 的 ref.id（数据）保持不动', () => {
    const out = sanitizeCard(input);
    expect(out.evidence[0]?.ref?.id).toBe(MAT_ID);
    expect(out.evidence[0]?.label).toBe('账单');
  });

  it('open/tool/dismiss 动作的结构与参数不动', () => {
    const out = sanitizeCard(input);
    expect(out.actions[1]?.do).toEqual({ kind: 'dismiss', mute: '24h' });
    expect(out.blocks[2]?.type).toBe('metrics');
  });

  it('note 块清掉角标与资料标签', () => {
    const out = sanitizeCard(input);
    const note = out.blocks[1];
    expect(note && note.type === 'note' ? note.text : '').toBe('角标与 x 都要清掉');
  });
});
