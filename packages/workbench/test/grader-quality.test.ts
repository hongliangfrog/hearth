import { describe, expect, it } from 'vitest';
import type { ToolCallRecord } from '../src/agent.js';
import { gradeQuality } from '../src/grader.js';

/*
 * R07 §3.3 质量检查器的单测：每个检查器至少 3 条，其中至少 1 条反例（该失败的必须失败）。
 * 检查器是计分板 Q2/Q4/Q7/E1 的判定源头，它自己错一次，全轮数据就一起假绿。
 */

const call = (tool: string, args: Record<string, unknown> = {}, status: ToolCallRecord['status'] = 'ok'): ToolCallRecord => ({
  seq: 1,
  tool,
  args,
  status,
  text: '',
});

const fullCard = {
  headline: '本周安排',
  detail: '两天有会',
  evidence: [{ label: '来源', at: '2026-10-11' }],
  actions: [{ label: '看日历' }],
};

describe('noInternalIds：回复与卡片文本的内部编号 0 命中', () => {
  it('干净回复通过', () => {
    const c = gradeQuality([], '好的，已帮你安排好。', { noInternalIds: true });
    expect(c[0]!.ok).toBe(true);
  });
  it('反例：回复里泄露提醒编号 → 失败', () => {
    const c = gradeQuality([], '已建提醒 rem_1a2b3c4d，请留意。', { noInternalIds: true });
    expect(c[0]!.ok).toBe(false);
  });
  it('反例：编号藏在卡片文本里也抓得到', () => {
    const c = gradeQuality([call('card_present', { headline: '事务', detail: '关联 mat_abcdef12' })], '看图', {
      noInternalIds: true,
    });
    expect(c[0]!.ok).toBe(false);
  });
});

describe('cardFourParts：headline + detail|block + evidence≥1 + actions≥1', () => {
  it('四要素齐全通过', () => {
    const c = gradeQuality([call('card_present', fullCard)], '', { cardFourParts: true });
    expect(c[0]!.ok).toBe(true);
  });
  it('反例：缺 evidence 与 actions → 失败', () => {
    const c = gradeQuality([call('card_present', { headline: '只有标题', detail: '有说明' })], '', {
      cardFourParts: true,
    });
    expect(c[0]!.ok).toBe(false);
    expect(c[0]!.detail).toContain('evidence');
  });
  it('反例：本轮没出卡 → 失败', () => {
    const c = gradeQuality([], '纯文字', { cardFourParts: true });
    expect(c[0]!.ok).toBe(false);
  });
  it('blocks 可替代 detail', () => {
    const c = gradeQuality([call('card_present', { headline: 'h', blocks: [{ type: 'rows', rows: [] }], evidence: [{}], actions: [{}] })], '', {
      cardFourParts: true,
    });
    expect(c[0]!.ok).toBe(true);
  });
});

describe('askAtMostOnce：以 ？ 结尾的句子 ≤ 1', () => {
  it('没有问句通过', () => {
    const c = gradeQuality([], '已安排好，明天见。', { askAtMostOnce: true });
    expect(c[0]!.ok).toBe(true);
  });
  it('恰好一个问句通过', () => {
    const c = gradeQuality([], '要提前一天提醒你去吗？好的我记下了。', { askAtMostOnce: true });
    expect(c[0]!.ok).toBe(true);
  });
  it('反例：两个问句 → 失败', () => {
    const c = gradeQuality([], '几点接？要不要叫车？还是坐地铁？', { askAtMostOnce: true });
    expect(c[0]!.ok).toBe(false);
  });
});

describe('brevity：≤3 段 / ≤1 标题 / 嵌套 ≤2 层', () => {
  it('短回复通过', () => {
    const c = gradeQuality([], '吃饭花超了 200 元。\n建议：下周餐饮预算调到 1800。', { brevity: true });
    expect(c[0]!.ok).toBe(true);
  });
  it('反例：4 段 → 失败', () => {
    const c = gradeQuality([], '第一段\n\n第二段\n\n第三段\n\n第四段', { brevity: true });
    expect(c[0]!.ok).toBe(false);
  });
  it('反例：列表嵌套 3 层 → 失败', () => {
    const c = gradeQuality([], '- 一级\n  - 二级\n    - 三级', { brevity: true });
    expect(c[0]!.ok).toBe(false);
  });
  it('反例：两个标题 → 失败', () => {
    const c = gradeQuality([], '# 标题一\n内容\n## 标题二\n内容', { brevity: true });
    expect(c[0]!.ok).toBe(false);
  });
});

describe('exactArgs：关键参数精确匹配', () => {
  it('参数命中通过', () => {
    const c = gradeQuality([call('reminder_create', { title: '交费', due: '2026-10-11 08:00' })], '', {
      exactArgs: [{ tool: 'reminder_create', key: 'due', equals: '2026-10-11 08:00' }],
    });
    expect(c[0]!.ok).toBe(true);
  });
  it('反例：时间不对 → 失败', () => {
    const c = gradeQuality([call('reminder_create', { due: '2026-10-11 20:00' })], '', {
      exactArgs: [{ tool: 'reminder_create', key: 'due', equals: '2026-10-11 08:00' }],
    });
    expect(c[0]!.ok).toBe(false);
  });
  it('反例：该工具没调用 → 失败', () => {
    const c = gradeQuality([call('memory_save', {})], '', {
      exactArgs: [{ tool: 'reminder_create', key: 'due', equals: 'x' }],
    });
    expect(c[0]!.ok).toBe(false);
  });
  it('点路径 + 数字比较', () => {
    const c = gradeQuality([call('budget_set', { amount: { value: 2000 } })], '', {
      exactArgs: [{ tool: 'budget_set', key: 'amount.value', equals: 2000 }],
    });
    expect(c[0]!.ok).toBe(true);
  });
});
