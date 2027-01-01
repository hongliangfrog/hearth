import { describe, expect, it } from 'vitest';
import {
  aliasForTask,
  assembleSystemPrompt,
  backoffMs,
  budgetMessage,
  budgetState,
  classifyFailure,
  dayStamp,
  effectiveTier,
  estimateCostCny,
  monthOf,
  nextStep,
  sharedPrefixLength,
  sumCost,
  tierForTask,
  tierOfAlias,
  withSameProviderRetry,
} from '../src/index.js';

describe('重试策略（需求 11.5）', () => {
  it('错误分类', () => {
    expect(classifyFailure(undefined)).toBe('transient');
    expect(classifyFailure(429)).toBe('transient');
    expect(classifyFailure(503)).toBe('transient');
    expect(classifyFailure(401)).toBe('provider');
    expect(classifyFailure(402)).toBe('provider');
    expect(classifyFailure(400)).toBe('request');
    expect(classifyFailure(422)).toBe('request');
  });

  it('瞬时错误同一来源重试一次，再换下一个候选；来源级错误直接换；请求错误放弃', () => {
    expect(nextStep(503, 0)).toBe('retry');
    expect(nextStep(503, 1)).toBe('next_candidate');
    expect(nextStep(undefined, 0)).toBe('retry');
    expect(nextStep(401, 0)).toBe('next_candidate');
    expect(nextStep(402, 0)).toBe('next_candidate');
    expect(nextStep(400, 0)).toBe('give_up');
  });

  it('withSameProviderRetry：失败一次后成功，只多调一次', async () => {
    let calls = 0;
    const r = await withSameProviderRetry(
      async () => {
        calls++;
        if (calls === 1) throw Object.assign(new Error('x'), { status: 503 });
        return 'ok';
      },
      { isAborted: () => false, sleep: async () => {} },
    );
    expect(r).toBe('ok');
    expect(calls).toBe(2);
  });

  it('连续两次瞬时失败：抛出最后一次错误（交给网关换候选），不会无限重试', async () => {
    let calls = 0;
    await expect(
      withSameProviderRetry(
        async () => {
          calls++;
          throw Object.assign(new Error('x'), { status: 500 });
        },
        { isAborted: () => false, sleep: async () => {} },
      ),
    ).rejects.toMatchObject({ status: 500 });
    expect(calls).toBe(2);
  });

  it('来源级错误和已取消的请求不原地重试', async () => {
    let calls = 0;
    await expect(
      withSameProviderRetry(
        async () => {
          calls++;
          throw Object.assign(new Error('x'), { status: 401 });
        },
        { isAborted: () => false, sleep: async () => {} },
      ),
    ).rejects.toBeDefined();
    expect(calls).toBe(1);

    calls = 0;
    await expect(
      withSameProviderRetry(
        async () => {
          calls++;
          throw Object.assign(new Error('x'), { status: 503 });
        },
        { isAborted: () => true, sleep: async () => {} },
      ),
    ).rejects.toBeDefined();
    expect(calls).toBe(1);
  });

  it('退避有上限', () => {
    expect(backoffMs(0, () => 0)).toBe(800);
    expect(backoffMs(1, () => 0)).toBe(1600);
    expect(backoffMs(10, () => 0)).toBe(3000);
  });
});

describe('模型档位（需求 18.1）', () => {
  const aliases = { 'hearth-auto': {}, 'hearth-fast': {}, 'hearth-think': {} };

  it('按任务选档', () => {
    expect(tierForTask('quick_capture')).toBe('fast');
    expect(tierForTask('review')).toBe('think');
    expect(tierForTask('media_item')).toBe('vision');
    expect(tierForTask('embedding')).toBe('embed');
  });

  it('档位缺失时回退；没有视觉档不退回文本模型', () => {
    expect(aliasForTask('chat', aliases, 'hearth-auto')).toBe('hearth-fast');
    expect(aliasForTask('review', { 'hearth-auto': {} }, 'hearth-auto')).toBe('hearth-auto');
    expect(aliasForTask('media_item', aliases, 'hearth-auto')).toBeUndefined();
    expect(aliasForTask('media_item', { ...aliases, 'hearth-vision': {} }, 'hearth-auto')).toBe('hearth-vision');
  });

  it('别名反查档位（费用记录用）：非四档别名记为 auto', () => {
    expect(tierOfAlias('hearth-fast')).toBe('fast');
    expect(tierOfAlias('hearth-think')).toBe('think');
    expect(tierOfAlias('hearth-vision')).toBe('vision');
    expect(tierOfAlias('hearth-embed')).toBe('embed');
    expect(tierOfAlias('hearth-auto')).toBe('auto');
    expect(tierOfAlias('gpt-9o')).toBe('auto');
    expect(tierOfAlias('')).toBe('auto');
  });
});

describe('前缀稳定排序', () => {
  it('稳定段在最前；同一天内多次组装，前缀完全相同', () => {
    const stable = '你是管家。规则：……'.repeat(20);
    const d1 = new Date('2026-10-07T01:00:00Z');
    const d2 = new Date('2026-10-07T13:45:00Z');
    const a = assembleSystemPrompt({ stable, dynamic: `今天 ${dayStamp(d1, 'Asia/Shanghai')}`, materials: '记忆 A' });
    const b = assembleSystemPrompt({ stable, dynamic: `今天 ${dayStamp(d2, 'Asia/Shanghai')}`, materials: '记忆 B，完全不同' });
    expect(sharedPrefixLength(a, b)).toBeGreaterThanOrEqual(stable.length + 2 + '今天 '.length);
    expect(a.startsWith(stable)).toBe(true);
  });

  it('时间只精确到天', () => {
    expect(dayStamp(new Date('2026-10-07T01:00:00Z'), 'Asia/Shanghai')).toBe(
      dayStamp(new Date('2026-10-07T14:00:00Z'), 'Asia/Shanghai'),
    );
    expect(dayStamp(new Date('2026-10-07T01:00:00Z'), 'Asia/Shanghai')).not.toMatch(/\d:\d/);
  });

  it('空段跳过', () => {
    expect(assembleSystemPrompt({ stable: 'S', dynamic: '', materials: 'M' })).toBe('S\n\nM');
  });
});

describe('费用与预算（需求 18.3、18.4）', () => {
  const prices = { 'deepseek-v4-flash': { inputPerM: 1, outputPerM: 2 } };

  it('按单价估算；没配单价的模型按 0 计', () => {
    expect(estimateCostCny(prices, 'deepseek-v4-flash', { promptTokens: 1_000_000, outputTokens: 500_000 })).toBe(2);
    expect(estimateCostCny(prices, 'unknown', { promptTokens: 1e6, outputTokens: 1e6 })).toBe(0);
    expect(sumCost([{ costCny: 0.1 }, { costCny: 0.2 }])).toBe(0.3);
  });

  it('80% 提示，100% 只保留 fast 档', () => {
    expect(budgetState(50, 100)).toBe('ok');
    expect(budgetState(80, 100)).toBe('warn');
    expect(budgetState(100, 100)).toBe('exhausted');
    expect(budgetState(999, 0)).toBe('ok');
    expect(effectiveTier('think', 'ok')).toBe('think');
    expect(effectiveTier('think', 'warn')).toBe('think');
    expect(effectiveTier('think', 'exhausted')).toBe('fast');
    expect(effectiveTier('embed', 'exhausted')).toBe('embed');
    expect(budgetMessage(50, 100)).toBeUndefined();
    expect(budgetMessage(85, 100)).toContain('85%');
    expect(budgetMessage(120, 100)).toContain('只用快速档');
  });

  it('月份', () => {
    expect(monthOf(new Date('2026-10-07T00:00:00Z'))).toBe('2026-10');
  });
});
