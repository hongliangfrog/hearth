/**
 * 剧本工具（R05 W3.5，需求 8.2、8.3、8.5）：走真实 ToolExecutor，断言
 * 未接线时报错、写后回读、审计留痕、以及"不替主人决定"这条边界。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import type { PlaybookRunRow, Scope, Store } from '@hearth/store';
import { TOOLS, ToolExecutor } from '../src/index.js';
import type { ExecuteOutcome, PlaybookAction, PlaybookServices } from '../src/index.js';

const SECRET = 'test-secret-test-secret-test-secret-00';
const RUN_ID = /^pbr_[a-f0-9]{32}$/;

/**
 * ok 结果的 data 落在 `out.result` 里（RunOutcome = {status:'ok'; result: ToolResult}）。
 * 下面每个调用点都先断过 status === 'ok'。
 */
type OkBody = { text?: string; data?: Record<string, unknown> };
const okBody = (out: ExecuteOutcome): OkBody =>
  (out as { result?: OkBody }).result ?? (out as unknown as OkBody);
const runIdOf = (out: ExecuteOutcome): string | undefined =>
  (okBody(out).data as { runId?: string } | undefined)?.runId;

function setup() {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const exec = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
  });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const caller = (over: Record<string, unknown> = {}) => ({
    householdId: household.id,
    memberId: owner.id,
    engineId: 'native',
    origin: 'user' as const,
    ...over,
  });
  return { store, exec, scope, caller };
}

/** 真写库的假服务：只假"剧本内容"，运行记录仍然落 store，好让写后回读有意义。 */
function fakeServices(store: Store, log: string[] = []): PlaybookServices {
  const ask: PlaybookAction = { type: 'ask', text: '取件码是多少？', key: 'code' };
  const touch = (runId: string, patch: Partial<PlaybookRunRow>) => {
    const run = store.playbooks.getRun(runId);
    if (run) store.playbooks.saveRun({ ...run, ...patch });
  };
  return {
    list: () => [{ id: 'parcel_pickup', title: '取快递', example: '我有快递到了' }],
    match: () => ({ id: 'parcel_pickup', title: '取快递' }),
    start: (scope, id, o) => {
      log.push(`start:${id}`);
      const run = store.playbooks.createRun(scope, {
        playbookId: id,
        matterId: o.matterId ?? null,
      });
      return { runId: run.id, created: true, action: ask };
    },
    answer: (_scope, runId, key, value) => {
      log.push(`answer:${key}=${value}`);
      const run = store.playbooks.getRun(runId);
      touch(runId, {
        inputs: { ...(run?.inputs ?? {}), [key]: value },
        asked: [...(run?.asked ?? []), key],
      });
      return { type: 'do', text: '去驿站取', stepId: 's2', title: '取件' };
    },
    stepDone: (_scope, runId) => {
      log.push('stepDone');
      const run = store.playbooks.getRun(runId);
      touch(runId, { stepIndex: (run?.stepIndex ?? 0) + 1 });
      return { type: 'done' };
    },
    wait: () => ({ type: 'wait', text: '等回音', days: 3 }),
    cancel: (_scope, runId) => {
      log.push('cancel');
      touch(runId, { status: 'cancelled' });
    },
    pendingDrafts: (householdId) =>
      store.playbooks
        .drafts(householdId, 'proposed')
        .map((d) => ({ id: d.id, kind: d.kind, steps: 4 })),
    decideDraft: (_scope, draftId, approve) => {
      log.push(`decide:${draftId}:${approve}`);
      if (!store.playbooks.draft(draftId)) return { ok: false, error: '没有这份草稿' };
      store.playbooks.decideDraft(draftId, approve ? 'approved' : 'rejected');
      return approve ? { ok: true, file: 'draft_parcel.yaml' } : { ok: true };
    },
  };
}

describe('playbook 工具：未接线', () => {
  it('没有注入剧本服务时如实报 not_available，不假装成功', async () => {
    const { exec, caller } = setup();
    const out = await exec.execute('playbook_list', {}, caller());
    expect(out.status).toBe('error');
    if (out.status === 'error') expect(out.code).toBe('not_available');
  });

  it('playbook_start 的运行没落库时，写后回读把它改成失败', async () => {
    const { exec, caller } = setup();
    // 注入一个"返回成功但什么都不写"的服务：verify.ts 的 playbook_start 回读应当抓出来
    exec.setServices({
      playbooks: {
        list: () => [{ id: 'parcel_pickup', title: '取快递' }],
        match: () => undefined,
        start: () => ({ runId: 'pbr_' + 'f'.repeat(32), created: true, action: { type: 'done' } }),
        answer: () => ({ type: 'done' }),
        stepDone: () => ({ type: 'done' }),
        wait: () => ({ type: 'done' }),
        cancel: () => {},
      },
    });
    const out = await exec.execute('playbook_start', { playbook: 'parcel_pickup' }, caller());
    expect(out.status).toBe('error');
    if (out.status === 'error') expect(out.code).toBe('verify_failed');
  });
});

describe('playbook 工具：接线后', () => {
  it('playbook_list 列出剧本与示例句', async () => {
    const { exec, caller, store } = setup();
    const log: string[] = [];
    exec.setServices({ playbooks: fakeServices(store, log) });
    const out = await exec.execute('playbook_list', {}, caller());
    expect(out.status).toBe('ok');
    expect(JSON.stringify(out)).toContain('取快递');
    expect(JSON.stringify(out)).toContain('我有快递到了');
  });

  it('playbook_start 写入运行、通过回读、留下审计', async () => {
    const { exec, caller, store } = setup();
    const log: string[] = [];
    exec.setServices({ playbooks: fakeServices(store, log) });
    const out = await exec.execute('playbook_start', { playbook: 'parcel_pickup' }, caller());
    expect(out.status).toBe('ok');
    expect(log).toEqual(['start:parcel_pickup']);

    const runId = runIdOf(out);
    expect(runId).toMatch(RUN_ID);
    expect(store.playbooks.getRun(runId!)).toBeDefined();

    const rows = store.db
      .prepare("SELECT action, decision FROM audit WHERE action = 'tool.playbook_start'")
      .all() as Array<{ action: string; decision: string }>;
    expect(rows.map((r) => r.decision)).toContain('ok');
  });

  it('不存在的剧本 ID 不写库、也不报错，只回一句找不到的话', async () => {
    const { exec, caller, store } = setup();
    exec.setServices({ playbooks: fakeServices(store) });
    const out = await exec.execute('playbook_start', { playbook: 'no_such_playbook' }, caller());
    expect(out.status).toBe('ok'); // 是"没做成"，不是"执行失败"
    expect(JSON.stringify(out)).toContain('没有剧本');
    expect(
      store.playbooks.activeRuns({
        householdId: caller().householdId,
        memberId: caller().memberId,
      }),
    ).toHaveLength(0);
  });

  it('playbook_answer 把答案写进运行，下一步变成 do', async () => {
    const { exec, caller, store } = setup();
    exec.setServices({ playbooks: fakeServices(store) });
    const started = await exec.execute('playbook_start', { playbook: 'parcel_pickup' }, caller());
    const runId = runIdOf(started)!;
    const out = await exec.execute(
      'playbook_answer',
      { runId, key: 'code', value: 'A12' },
      caller(),
    );
    expect(out.status).toBe('ok');
    expect(JSON.stringify(out)).toContain('取件');
    expect(store.playbooks.getRun(runId)!.inputs['code']).toBe('A12');
    expect(store.playbooks.getRun(runId)!.asked).toContain('code');
  });

  it('playbook_step_done 推进一步', async () => {
    const { exec, caller, store } = setup();
    exec.setServices({ playbooks: fakeServices(store) });
    const started = await exec.execute('playbook_start', { playbook: 'parcel_pickup' }, caller());
    const runId = runIdOf(started)!;
    const out = await exec.execute('playbook_step_done', { runId }, caller());
    expect(out.status).toBe('ok');
    expect(store.playbooks.getRun(runId)!.stepIndex).toBe(1);
  });

  it('草稿处理：批准写状态、拒绝也写状态，猜来的 ID 不会成功', async () => {
    const { exec, caller, store, scope } = setup();
    exec.setServices({ playbooks: fakeServices(store) });
    const draft = store.playbooks.proposeDraft(scope.householdId, 'parcel', 'id: draft_parcel\n');
    expect(draft).toBeDefined();

    const listed = await exec.execute('playbook_draft_list', {}, caller());
    expect(JSON.stringify(listed)).toContain(draft!.id);

    const ok = await exec.execute(
      'playbook_draft_decide',
      { draftId: draft!.id, approve: true },
      caller(),
    );
    expect(ok.status).toBe('ok');
    expect(store.playbooks.draft(draft!.id)!.status).toBe('approved');

    const rejected = await exec.execute(
      'playbook_draft_decide',
      { draftId: 'pbd_' + '0'.repeat(32), approve: false },
      caller(),
    );
    expect(JSON.stringify(rejected)).toContain('没能处理这份草稿');
  });

  it('参数校验：非法 runId / 剧本 ID 一律挡在工具外', async () => {
    const { exec, caller, store } = setup();
    exec.setServices({ playbooks: fakeServices(store) });
    const bad = await exec.execute(
      'playbook_answer',
      { runId: 'nope', key: 'code', value: '1' },
      caller(),
    );
    expect(bad.status).toBe('error');
    if (bad.status === 'error') expect(bad.code).toBe('invalid_arguments');
    const badId = await exec.execute('playbook_start', { playbook: 'Bad-ID' }, caller());
    expect(badId.status).toBe('error');
  });

  it('剧本工具的风险声明：全部本地可撤销写——没有任何一个能自动对外发送', () => {
    const names = TOOLS.filter((t) => t.name.startsWith('playbook_'));
    expect(names.map((t) => t.name).sort()).toEqual([
      'playbook_answer',
      'playbook_draft_decide',
      'playbook_draft_list',
      'playbook_list',
      'playbook_start',
      'playbook_step_done',
    ]);
    for (const t of names) {
      if (t.risk === 'read') continue;
      // 写类剧本工具必须：不对外、可撤销。对外发送类动作在剧本里只能是 handoff（交回主人）
      expect(t.external).toBe(false);
      expect(t.reversible).toBe(true);
      expect(t.domain).toBe('butler');
    }
  });

  it('剧本工具的描述里写清了硬限制边界（handoff 交回主人）', () => {
    const start = TOOLS.find((t) => t.name === 'playbook_start')!;
    expect(start.description).toContain('handoff');
    expect(start.description).toContain('交回主人');
    const decide = TOOLS.find((t) => t.name === 'playbook_draft_decide')!;
    expect(decide.description).toContain('不能替主人决定');
  });
});
