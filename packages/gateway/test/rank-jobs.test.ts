/**
 * E3-14 演化定时工作的节奏判定：5 分钟快档 / 每天 06:30 探测 / 每周一 08:00 账本体检。
 * rank/exec/facts 用桩替掉（真实行为在 facts-service / facts-llm 各自测试里覆盖），
 * 这里只验证 EvolutionJobs 自己的调度和"探测只进池、不直接推送"。
 */
import { beforeEach, describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import type { ExecService } from '../src/exec/service.js';
import type { FactService } from '../src/facts/service.js';
import { detectAll } from '../src/rank/detectors.js';
import { EvolutionJobs } from '../src/rank/jobs.js';
import type { AuditIssue } from '../src/facts/service.js';
import type { SuggestionService } from '../src/rank/service.js';

const logger = createLogger({ level: 'silent' });
let store: Store;
let scope: Scope;

beforeEach(() => {
  store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  scope = { householdId: household.id, memberId: owner.id };
});

interface Harness {
  offers: Array<{ category?: string; title: string; origin?: string }>;
  sweeps: { n: number };
  notified: string[];
  jobs: EvolutionJobs;
  setNow: (d: Date) => void;
}

function harness(auditIssues: AuditIssue[] = []): Harness {
  const offers: Harness['offers'] = [];
  const sweeps = { n: 0 };
  const notified: string[] = [];
  let now = new Date(2026, 9, 12, 8, 30); // 本地 2026-10-12 08:30，周一
  const rank = {
    offer: async (_s: Scope, w: { category?: string; title: string; origin?: string }) => {
      offers.push(w);
      return undefined as never;
    },
  } as unknown as SuggestionService;
  const exec = {
    sweep: async () => {
      sweeps.n += 1;
    },
  } as unknown as ExecService;
  const facts = {
    audit: () => auditIssues,
  } as unknown as FactService;
  const jobs = new EvolutionJobs({
    store,
    logger,
    facts,
    rank,
    exec,
    members: () => [scope],
    notifyOwner: (_s, title) => {
      notified.push(title);
    },
    now: () => now,
  });
  return { offers, sweeps, notified, jobs, setNow: (d) => (now = d) };
}

const issue = (i: number): AuditIssue => ({ kind: 'missing', factId: `f${i}`, text: `体检问题 ${i}` });

describe('EvolutionJobs 节奏', () => {
  it('周一 08:30：快档扫一次 + 探测（无事实为 0 条）+ 体检 3 条进池，全程不直接推送', async () => {
    const h = harness([issue(1), issue(2), issue(3)]);
    await h.jobs.tick();
    expect(h.sweeps.n).toBe(1);
    expect(h.offers.length).toBe(3);
    expect(h.offers.every((o) => o.category === 'audit' && o.origin === 'detector')).toBe(true);
    expect(h.notified.length).toBe(0);
  });

  it('同一天再 tick：体检和探测不重复，5 分钟到了才再扫快档', async () => {
    const h = harness([issue(1)]);
    await h.jobs.tick(); // 08:30
    h.setNow(new Date(2026, 9, 12, 8, 31)); // 1 分钟后
    await h.jobs.tick();
    expect(h.sweeps.n).toBe(1);
    expect(h.offers.length).toBe(1);
    h.setNow(new Date(2026, 9, 12, 8, 36)); // 6 分钟后
    await h.jobs.tick();
    expect(h.sweeps.n).toBe(2);
    expect(h.offers.length).toBe(1); // daily/weekly 当天不重跑
  });

  it('周二 06:00：不到 06:30 不探测；06:35 探测跑且不是周一不再体检', async () => {
    store.facts.insert(scope, {
      kind: 'asset_doc',
      title: '护照',
      attrs: {},
      confidence: 0.9,
      dedupeKey: 'passport:t',
      dueAt: new Date(Date.now() + 5 * 86_400_000).toISOString(),
    });
    const at0635 = new Date(2026, 9, 13, 6, 35);
    const expected = detectAll(store.facts.list(scope, { limit: 200 }), at0635).length;
    const h = harness([]);
    h.setNow(new Date(2026, 9, 13, 6, 0)); // 周二 06:00
    await h.jobs.tick();
    expect(h.offers.length).toBe(0);
    h.setNow(at0635);
    await h.jobs.tick();
    expect(h.offers.length).toBe(expected);
    expect(h.offers.every((o) => o.origin === 'detector')).toBe(true);
  });

  it('反例：非周一即使过了 08:00 也不做周体检', async () => {
    const h = harness([issue(1), issue(2), issue(3)]);
    h.setNow(new Date(2026, 9, 13, 20, 0)); // 周二 20:00
    await h.jobs.tick();
    // daily 跑了（探测，无事实=0 条），weekly 没跑（体检 3 条不在）
    expect(h.offers.filter((o) => o.category === 'audit').length).toBe(0);
  });
});
