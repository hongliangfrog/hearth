/**
 * E3-08：LLM 补抽（设计 §4.4）。用假模型，覆盖：合格落库、不合格丢弃、坏输出、越界 idx、模型抛错。
 * 红线：模型输出一律先校验再落库，绝不把半截 JSON 写进数据库；无论成败都标记已处理，防止卡批。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope } from '@hearth/store';
import { FactService } from '../src/facts/service.js';
import { buildExtractPrompt, runLlmExtract } from '../src/facts/llm-extract.js';
import type { ExtractTextCall } from '../src/facts/llm-extract.js';

const logger = createLogger({ level: 'silent' });

function setup(_think?: ExtractTextCall) { // think 由各用例注入 deps，这里不直接用
  const db = openDatabase(':memory:');
  const store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const facts = new FactService(store, logger);
  // 造一条待补抽事件（P1 聊天要点走 llm 档）
  store.lifeEvents.add(scope, { source: 'notification', sourceId: 'chat-1', body: '老婆：记得10月20号前给妈妈买体检预约', extractor: 'llm', tier: 'P1' });
  return { db, store, scope, facts };
}

describe('runLlmExtract', () => {
  it('合格输出：事实落库，事件标 extracted', async () => {
    const { db, store, scope, facts } = setup(async () =>
      JSON.stringify([{ idx: 0, facts: [{ kind: 'commitment', title: '给妈妈约体检', who: '我', toWhom: '妈妈', what: '预约体检', dueAt: '2026-10-20T00:00:00Z', confidence: 0.8 }] }]),
    );
    const written = await runLlmExtract({ store, facts, logger, think: async () =>
      '[{"idx":0,"facts":[{"kind":"commitment","title":"给妈妈约体检","who":"我","toWhom":"妈妈","what":"预约体检","dueAt":"2026-10-20T00:00:00Z"}]}]' }, scope);
    expect(written).toBe(1);
    expect(db.prepare<[], { c: number }>("SELECT COUNT(*) AS c FROM fact WHERE kind = 'commitment'").get()?.c).toBe(1);
    expect(store.lifeEvents.findBySource(scope, 'notification', 'chat-1')?.status).toBe('extracted');
    expect(facts).toBeDefined();
  });

  it('schema 不合格的事实：丢弃，不落库，也不抛', async () => {
    const { store, scope, facts } = setup(async () => '');
    const written = await runLlmExtract(
      { store, facts, logger, think: async () => '[{"idx":0,"facts":[{"kind":"commitment","title":""},{"kind":"bogus","title":"x"}]}]' },
      scope,
    );
    expect(written).toBe(0);
    expect(store.db.prepare<[], { c: number }>('SELECT COUNT(*) AS c FROM fact').get()?.c).toBe(0);
  });

  it('模型输出带前后噪声的 JSON 数组也能解析；完全不是 JSON 当空批处理', async () => {
    const a = setup(async () => '');
    const w1 = await runLlmExtract({ store: a.store, facts: a.facts, logger, think: async () => '好的：[{"idx":0,"facts":[{"kind":"person","title":"张医生","name":"张医生","relation":"牙医"}]}] 以上。' }, a.scope);
    expect(w1).toBe(1);
    const b = setup(async () => '');
    const w2 = await runLlmExtract({ store: b.store, facts: b.facts, logger, think: async () => '我不知道' }, b.scope);
    expect(w2).toBe(0);
  });

  it('idx 越界忽略；只处理每批前 10 条（pendingForLlm 限量）', async () => {
    const s = setup(async () => '');
    for (let i = 0; i < 12; i++) s.store.lifeEvents.add(s.scope, { source: 'observation', sourceId: `o-${i}`, body: `观察 ${i}`, extractor: 'llm' });
    let asked = 0;
    const written = await runLlmExtract(
      { store: s.store, facts: s.facts, logger, think: async () => { asked++; return '[{"idx":99,"facts":[{"kind":"place","title":"学校","name":"学校","placeKind":"school"}]}]'; } },
      s.scope,
    );
    expect(asked).toBe(1);
    expect(written).toBe(0); // idx=99 越界全部忽略
  });

  it('模型抛错：不崩，本批仍标记 extracted（不反复卡住）', async () => {
    const s = setup(async () => '');
    const written = await runLlmExtract(
      { store: s.store, facts: s.facts, logger, think: async () => { throw new Error('模型 500'); } },
      s.scope,
    );
    expect(written).toBe(0);
    expect(s.store.lifeEvents.findBySource(s.scope, 'notification', 'chat-1')?.status).toBe('extracted');
  });

  it('待补抽为空：一次模型都不调', async () => {
    const s = setup(async () => '');
    s.store.lifeEvents.setStatus(s.scope, s.store.lifeEvents.findBySource(s.scope, 'notification', 'chat-1')!.id, 'extracted');
    let called = 0;
    const written = await runLlmExtract({ store: s.store, facts: s.facts, logger, think: async () => { called++; return '[]'; } }, s.scope);
    expect(written).toBe(0);
    expect(called).toBe(0);
  });
});

describe('buildExtractPrompt', () => {
  it('带隐私前缀和"证件号只写后 4 位"规则；money 只在明确已付时才抽', () => {
    const p = buildExtractPrompt([{ body: '已付物业费 320 元', id: 'x', source: 'sms', sourceId: 's', fingerprint: 'f', tier: 'P2', title: null, fields: {}, extractor: 'llm', status: 'new', mergedInto: null, occurredAt: '', createdAt: '', expiresAt: '' }]);
    expect(p).toContain('[hearth:private]');
    expect(p).toContain('后 4 位');
    expect(p).toContain('已付/已收');
    expect(p).toContain('已付物业费 320 元');
  });
  // R16：extract-300 真跑 87% 时最大的失分组是"证件 + 要做的事"被判成 commitment，不是 asset_doc。
  // 这条规则同时写进了评测集与生产提示词，断言防它丢。
  it('证件、保单、合同名优先给 asset_doc（即使句中同时提到要办的事）', () => {
    const p = buildExtractPrompt([{ body: '居住证每年签注一次', id: 'x', source: 'sms', sourceId: 's', fingerprint: 'f', tier: 'P2', title: null, fields: {}, extractor: 'llm', status: 'new', mergedInto: null, occurredAt: '', createdAt: '', expiresAt: '' }]);
    expect(p).toContain('就给 asset_doc');
    expect(p).toContain('居住证');
    expect(p).toContain('即使同一句还提到要办的事');
  });
});
