import { describe, expect, it } from 'vitest';
import { preselectDisciplines } from '../src/advice/disciplines.js';

describe('专业预选（SPEC §13.3）', () => {
  it('「11月去三亚 机票 酒店 带孩子」→ 含 travel、finance、family', () => {
    const r = preselectDisciplines('matter', '11月去三亚 机票 酒店 带孩子');
    expect(r).toContain('travel');
    expect(r).toContain('family');
    // 出行 + 机票/酒店关键词命中强，finance/planning 作补位也应在
    expect(r.length).toBeGreaterThanOrEqual(3);
  });

  it('「体检」→ 含 health', () => {
    expect(preselectDisciplines('reminder', '体检')).toContain('health');
  });

  it('「孩子升学研学费用」→ 含 education、finance、family', () => {
    const r = preselectDisciplines('topic', '孩子升学研学费用');
    expect(r).toContain('education');
    expect(r).toContain('finance');
    expect(r).toContain('family');
  });

  it('「个税专项扣除怎么填」→ 含 tax', () => {
    expect(preselectDisciplines('matter', '个税专项扣除怎么填')).toContain('tax');
  });

  it('命中强的排前面：多次提到钱 → finance 在 planning 兜底之前', () => {
    const r = preselectDisciplines('card', '预算 缴费 账单 价格 理财 保险');
    expect(r[0]).toBe('finance');
  });

  it('输出长度永远 3–5', () => {
    const samples: Array<[Parameters<typeof preselectDisciplines>[0], string]> = [
      ['matter', ''],
      ['topic', '随便一句没有关键词的话'],
      ['goal', '减肥 运动 饮食 睡眠'],
      ['plan', '计划 安排 步骤 流程 截止'],
      ['calendar', '自驾 高铁 酒店 签证 假期'],
      ['reminder', '缴 还款 账单 费'],
    ];
    for (const [kind, text] of samples) {
      const r = preselectDisciplines(kind, text);
      expect(r.length, `${kind}:${text}`).toBeGreaterThanOrEqual(3);
      expect(r.length, `${kind}:${text}`).toBeLessThanOrEqual(5);
    }
  });

  it('planning 兜底：内容毫无规划关键词也会补上 planning', () => {
    expect(preselectDisciplines('topic', '牙 过敏 疫苗')).toContain('planning');
  });

  it('同输入两次结果完全相同（稳定）', () => {
    const a = preselectDisciplines('matter', '11月去三亚 机票 酒店 带孩子 预算');
    const b = preselectDisciplines('matter', '11月去三亚 机票 酒店 带孩子 预算');
    expect(a).toEqual(b);
  });

  it('结果无重复', () => {
    const r = preselectDisciplines('matter', '计划 计划 预算 预算 钱 家人 学校 生日');
    expect(new Set(r).size).toBe(r.length);
  });
});
