import { describe, expect, it } from 'vitest';
import { ActiveTurns } from '../src/active-turns.js';

const base = { householdId: 'h1', memberId: 'm1', engineId: 'dsh' };

describe('ActiveTurns', () => {
  it('只有一个进行中的轮次时原样返回', () => {
    const t = new ActiveTurns();
    const a = t.begin({ ...base, conversationId: 'c1', origin: 'user' });
    expect(t.resolve('h1', 'm1', 'dsh')?.turnId).toBe(a.turnId);
  });

  it('轮次结束后不再返回', () => {
    const t = new ActiveTurns();
    const a = t.begin({ ...base, conversationId: 'c1', origin: 'user' });
    t.end(a.turnId);
    expect(t.resolve('h1', 'm1', 'dsh')).toBeUndefined();
    expect(t.size).toBe(0);
  });

  it('并行多个轮次时，来源取最不可信的，会话取最近的', async () => {
    const t = new ActiveTurns();
    t.begin({ ...base, conversationId: 'chat', origin: 'user' });
    await new Promise((r) => setTimeout(r, 3));
    t.begin({ ...base, conversationId: 'steward', origin: 'untrusted_content' });
    const r = t.resolve('h1', 'm1', 'dsh');
    expect(r?.origin).toBe('untrusted_content');
    expect(r?.conversationId).toBe('steward');
  });

  it('isBusy 只认正在进行的会话，结束后即空闲（D4 删除挡并发）', () => {
    const t = new ActiveTurns();
    const a = t.begin({ ...base, conversationId: 'c1', origin: 'user' });
    expect(t.isBusy('c1')).toBe(true);
    expect(t.isBusy('c2')).toBe(false);
    t.end(a.turnId);
    expect(t.isBusy('c1')).toBe(false);
  });

  it('不会串到别的成员或别的引擎', () => {
    const t = new ActiveTurns();
    t.begin({ ...base, conversationId: 'c1', origin: 'user' });
    expect(t.resolve('h1', 'm2', 'dsh')).toBeUndefined();
    expect(t.resolve('h1', 'm1', 'hermes')).toBeUndefined();
    expect(t.resolve('h2', 'm1', 'dsh')).toBeUndefined();
  });
});
