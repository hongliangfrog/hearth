/**
 * 剧本服务适配器（R05 W3.5）：`NextAction` → 扁平结构的每个分支，以及
 * 注入后的 list / match / start / answer / stepDone / cancel 行为。
 *
 * 批准草稿写文件那部分单独在 draft-approve.test.ts 里测（要建临时目录）。
 */
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { PlaybookRegistry, PlaybookService, adaptPlaybooks, parsePlaybook, toWireAction } from '../src/index.js';

const SECRET = 'test-secret-test-secret-test-secret-00';

/** 一份覆盖全部四种步骤性质的剧本：ask / do / wait / decide / handoff / done 都能走到。 */
const DEMO_YAML = `id: t_demo
title: 测试流程
kinds:
  - demo
keywords:
  - 测试
needs:
  - key: code
    ask: 取件码是多少？
    type: text
steps:
  - id: s1
    title: 先问一句
    kind: auto
    hint: 问 {{code}}
  - id: s2
    title: 等回音
    kind: wait
    waitDays: 3
    hint: 等对方回复
  - id: s3
    title: 你决定
    kind: decide
    question: 要不要退掉？
    options:
      - 退
      - 不退
  - id: s4
    title: 交回主人
    kind: handoff
    hint: 主人自己去柜台办
version: 1
`;

function playbookDir(): string {
  const dir = mkdtempSync(join(tmpdir(), 'hearth-pb-'));
  writeFileSync(join(dir, 't_demo.yaml'), DEMO_YAML, 'utf8');
  return dir;
}

function setup(): { store: Store; scope: Scope; dir: string; svc: ReturnType<typeof adaptPlaybooks> } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const dir = playbookDir();
  const registry = new PlaybookRegistry(dir);
  registry.load();
  const service = new PlaybookService({ store, registry });
  return { store, scope, dir, svc: adaptPlaybooks({ service, registry, store, draftDir: dir }) };
}

describe('toWireAction：六个分支各自压平', () => {
  const pb = parsePlaybook(DEMO_YAML, 't_demo');

  it('还有没问的 need → ask，带 key', () => {
    const a = toWireAction({ type: 'ask', need: pb.needs[0]!, question: '取件码是多少？' });
    expect(a).toEqual({ type: 'ask', text: '取件码是多少？', key: 'code' });
  });

  it('auto 步骤 → do，带 stepId 与 title', () => {
    const a = toWireAction({ type: 'do', step: pb.steps[0]!, index: 0, prompt: '问 code' });
    expect(a).toEqual({ type: 'do', text: '问 code', stepId: 's1', title: '先问一句' });
  });

  it('wait 步骤 → wait，带天数', () => {
    const a = toWireAction({ type: 'wait', step: pb.steps[1]!, index: 1, days: 3, prompt: '等对方回复' });
    expect(a).toEqual({ type: 'wait', text: '等对方回复', stepId: 's2', title: '等回音', days: 3 });
  });

  it('decide 步骤 → decide，带选项', () => {
    const a = toWireAction({
      type: 'decide',
      step: pb.steps[2]!,
      index: 2,
      question: '要不要退掉？',
      options: ['退', '不退'],
    });
    expect(a).toEqual({ type: 'decide', text: '要不要退掉？', stepId: 's3', title: '你决定', options: ['退', '不退'] });
  });

  it('handoff 步骤 → handoff（只有提示，没有任何可执行动作）', () => {
    const a = toWireAction({ type: 'handoff', step: pb.steps[3]!, index: 3, prompt: '主人自己去柜台办' });
    expect(a).toEqual({ type: 'handoff', text: '主人自己去柜台办', stepId: 's4', title: '交回主人' });
  });

  it('done → 只有类型，不带任何多余字段', () => {
    expect(toWireAction({ type: 'done' })).toEqual({ type: 'done' });
  });
});

describe('adaptPlaybooks：接在真 store 上', () => {
  it('list 按 id 排序并带示例；match 命中返回 id + title', () => {
    const { svc } = setup();
    expect(svc.list()).toEqual([{ id: 't_demo', title: '测试流程' }]);
    expect(svc.match({ kind: 'demo', title: '要测试一下' })).toEqual({ id: 't_demo', title: '测试流程' });
    expect(svc.match({ kind: 'other', title: '完全无关的事' })).toBeUndefined();
  });

  it('start 建运行、幂等（同一事务重复 start 返回同一条），created 如实', () => {
    const { svc, store, scope } = setup();
    const m = store.matters.upsert(scope, { kind: 'demo', title: '测试一件事', fields: {}, dedupeKey: 't:1' }).matter;
    const first = svc.start(scope, 't_demo', { matterId: m.id });
    expect(first.created).toBe(true);
    expect(first.action.type).toBe('ask'); // needs 还没答案 → 先问
    expect(store.playbooks.getRun(first.runId)!.playbookId).toBe('t_demo');

    const again = svc.start(scope, 't_demo', { matterId: m.id });
    expect(again.created).toBe(false);
    expect(again.runId).toBe(first.runId);
    expect(store.playbooks.activeRuns(scope)).toHaveLength(1);
  });

  it('start 时 inputs 已给的 need 不再问（只问一次）', () => {
    const { svc, scope } = setup();
    const r = svc.start(scope, 't_demo', { inputs: { code: 'A12' } });
    expect(r.action.type).toBe('do');
    expect(r.action.text).toContain('A12');
  });

  it('answer 记下答案并推进；stepDone 一步一步走；cancel 置为取消', () => {
    const { svc, store, scope } = setup();
    const r = svc.start(scope, 't_demo', {});
    const answered = svc.answer(scope, r.runId, 'code', 'B77');
    expect(answered.type).toBe('do');
    expect(store.playbooks.getRun(r.runId)!.inputs['code']).toBe('B77');

    const afterStep = svc.stepDone(scope, r.runId);
    expect(afterStep.type).toBe('wait'); // 下一步是 wait
    expect(afterStep.days).toBe(3);

    svc.cancel(scope, r.runId);
    expect(store.playbooks.getRun(r.runId)!.status).toBe('cancelled');
    // 取消之后再问，剧本给的是 done（不会再往下派活）
    expect(svc.answer(scope, r.runId, 'code', 'C1').type).toBe('done');
  });

  it('不存在的剧本 ID：start 抛错，由调用方（工具）兜住', () => {
    const { svc, scope } = setup();
    expect(() => svc.start(scope, 'no_such', {})).toThrow();
  });

  it('pendingDrafts 只列合法草稿（解析不出步骤的跳过）', () => {
    const { svc, store, scope } = setup();
    store.playbooks.proposeDraft(scope.householdId, 'demo', DEMO_YAML.replace('t_demo', 'draft_demo'));
    store.playbooks.proposeDraft(scope.householdId, 'broken', 'id: 不是合法 YAML\n');
    const drafts = svc.pendingDrafts(scope.householdId);
    expect(drafts).toHaveLength(1);
    expect(drafts[0]!.kind).toBe('demo');
    expect(drafts[0]!.steps).toBe(4);
  });

  it('wait 与 cancel 之外没有隐藏状态变化：run 的 stepIndex 只由 stepDone 推进', () => {
    const { svc, store, scope } = setup();
    const r = svc.start(scope, 't_demo', { inputs: { code: 'x' } });
    const before = store.playbooks.getRun(r.runId)!.stepIndex;
    svc.wait(scope, r.runId);
    expect(store.playbooks.getRun(r.runId)!.stepIndex).toBe(before);
    expect(store.playbooks.getRun(r.runId)!.status).toBe('waiting');
  });
});
