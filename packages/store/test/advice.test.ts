/**
 * R06 M7 专家顾问存储层（SPEC §13.4）。用 :memory: 库，不碰线上：
 * 覆盖 create/get、addVersion 的事务版本号 1→2、bySubject/byConversation 唯一、
 * refresh 回 generating 且不清零版本、summaries 批量、scope 隔离。
 */
import { describe, expect, it } from 'vitest';
import type { AdviceVersion, DisciplineId, SubjectKind } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';

const SECRET = 'test-secret-test-secret-test-secret-00';

function freshStore(): { store: Store; scope: Scope; other: Scope } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const second = store.members.add(household.id, { name: '家人', role: 'adult' });
  return {
    store,
    scope: { householdId: household.id, memberId: owner.id },
    other: { householdId: household.id, memberId: second.id },
  };
}

function createAdvice(store: Store, scope: Scope, kind: SubjectKind = 'matter', subjectId = 'mat_abc123') {
  return store.advice.create(scope, {
    subjectKind: kind,
    subjectId,
    subjectTitle: '11 月去三亚',
    fingerprint: 'deadbeefdeadbeef',
    disciplines: ['travel', 'finance', 'planning'] as DisciplineId[],
    conversationId: 'cnv绑定会话'.slice(0, 20) + subjectId,
  });
}

/** 一份合法的 AdviceVersion（存储层只把它当 payload 存取，versions() 会读 changeNote）。 */
function versionPayload(v: number, changeNote?: string): AdviceVersion {
  return {
    version: v,
    summary: '错峰去三亚提前订票最划算',
    because: ['因为你预算控制在三千以内'],
    perspectives: [
      { discipline: 'travel', headline: '机票与中转', points: ['提前 45 天在「12306」比价'] },
      { discipline: 'finance', headline: '预算分配', points: ['住宿每晚 600 元内'] },
      { discipline: 'planning', headline: '行前倒排', points: ['出发前 3 天订好'] },
    ],
    tradeoffs: [{ between: ['finance', 'travel'], text: '想省机票就得接受中转多两小时' }],
    plan: [{ step: '订往返机票', who: 'me', due: '2026-09-21' }],
    questions: [],
    replaced: [],
    evidence: [],
    disciplines: [
      { id: 'travel', label: '出行规划', regulated: false },
      { id: 'finance', label: '家庭财务', regulated: false },
      { id: 'planning', label: '项目与时间管理', regulated: false },
    ],
    createdAt: new Date().toISOString(),
    sourceEngine: 'butler',
    ...(changeNote !== undefined ? { changeNote } : {}),
  };
}

describe('AdviceRepo（R06 M7）', () => {
  it('create：adv_ 前缀、status=generating、current_version=0', () => {
    const { store, scope } = freshStore();
    const a = createAdvice(store, scope);
    expect(a.id.startsWith('adv_')).toBe(true);
    expect(a.status).toBe('generating');
    expect(a.currentVersion).toBe(0);
    expect(a.disciplines).toEqual(['travel', 'finance', 'planning']);
    expect(store.advice.get(scope, a.id)?.subjectTitle).toBe('11 月去三亚');
  });

  it('addVersion 两次：版本号 1、2，状态转 ready', () => {
    const { store, scope } = freshStore();
    const a = createAdvice(store, scope);
    const v1 = store.advice.addVersion(scope, a.id, versionPayload(1), 'butler');
    expect(v1).toBe(1);
    const v2 = store.advice.addVersion(scope, a.id, versionPayload(2, '按补充的三千预算重排住宿'), 'butler');
    expect(v2).toBe(2);
    const after = store.advice.get(scope, a.id);
    expect(after?.status).toBe('ready');
    expect(after?.currentVersion).toBe(2);
    const versions = store.advice.versions(scope, a.id);
    expect(versions.map((x) => x.version)).toEqual([2, 1]);
    expect(versions[0]?.changeNote).toContain('预算');
    expect(versions[1]?.changeNote).toBeNull();
  });

  it('version() 取回完整 payload；他人 scope 读不到', () => {
    const { store, scope, other } = freshStore();
    const a = createAdvice(store, scope);
    store.advice.addVersion(scope, a.id, versionPayload(1), 'butler');
    const got = store.advice.version(scope, a.id, 1);
    expect(got?.payload.summary).toBe('错峰去三亚提前订票最划算');
    expect(got?.sourceEngine).toBe('butler');
    expect(store.advice.get(other, a.id)).toBeUndefined();
    expect(store.advice.version(other, a.id, 1)).toBeUndefined();
  });

  it('bySubject 唯一：同 (kind,subjectId) 命中同一条；byConversation 命中绑定会话', () => {
    const { store, scope } = freshStore();
    const a = createAdvice(store, scope, 'matter', 'mat_same');
    const byS = store.advice.bySubject(scope, 'matter', 'mat_same');
    expect(byS?.id).toBe(a.id);
    expect(store.advice.byConversation(scope, a.conversationId)?.id).toBe(a.id);
    expect(store.advice.bySubject(scope, 'matter', 'mat_不存在')).toBeUndefined();
  });

  it('refresh 回 generating、更新指纹，但不清零已有版本', () => {
    const { store, scope } = freshStore();
    const a = createAdvice(store, scope);
    store.advice.addVersion(scope, a.id, versionPayload(1), 'butler');
    store.advice.refresh(scope, a.id, 'ffffffffffffffff', '新标题', ['finance', 'planning', 'risk']);
    const after = store.advice.get(scope, a.id);
    expect(after?.status).toBe('generating');
    expect(after?.fingerprint).toBe('ffffffffffffffff');
    expect(after?.currentVersion).toBe(1);
    expect(store.advice.version(scope, a.id, 1)).toBeDefined();
  });

  it('setTask / setStatus：写 task_id、置 failed 带 error', () => {
    const { store, scope } = freshStore();
    const a = createAdvice(store, scope);
    store.advice.setTask(scope, a.id, 'tsk_12345678');
    expect(store.advice.get(scope, a.id)?.taskId).toBe('tsk_12345678');
    store.advice.setStatus(scope, a.id, 'failed', '没有生成出建议');
    const failed = store.advice.get(scope, a.id);
    expect(failed?.status).toBe('failed');
    expect(failed?.error).toBe('没有生成出建议');
  });

  it('summaries 批量：命中的返回，未建的跳过', () => {
    const { store, scope } = freshStore();
    const a = createAdvice(store, scope, 'matter', 'mat_one');
    createAdvice(store, scope, 'plan', 'pln_two');
    const list = store.advice.summaries(scope, [
      { kind: 'matter', id: 'mat_one' },
      { kind: 'plan', id: 'pln_two' },
      { kind: 'reminder', id: 'rem_none' },
    ]);
    expect(list).toHaveLength(2);
    expect(list.find((x) => x.id === a.id)?.subjectKind).toBe('matter');
  });
});
