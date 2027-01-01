import type { Scope, Store } from '@hearth/store';
import { stringify as stringifyYaml } from 'yaml';
import type { PlaybookRegistry } from './registry.js';
import { parsePlaybook } from './registry.js';
import {
  autofillNeeds,
  completeStep,
  nextAction,
  recordAnswer,
  resume,
  setWaiting,
  stepsForMatter,
} from './runner.js';
import type { NextAction, RunState } from './runner.js';
import type { Playbook } from './schema.js';

/*
 * 剧本服务：把纯状态机（runner.ts）接到存储上。
 * - start：为事务启动一次运行（幂等：同一事务已有运行就返回它）；
 * - advance：根据事件推进，并把"下一步 / 下一步时间 / 阶段"同步到事务账本；
 * - maybeDraft：同类事务第 3 次出现且没有剧本时起草一份草稿，走 matter_decide 请主人批准。
 */

export interface PlaybookServiceDeps {
  store: Store;
  registry: PlaybookRegistry;
  now?: () => Date;
}

const toState = (run: { playbookId: string; status: RunState['status']; stepIndex: number; inputs: Record<string, unknown>; asked: string[] }): RunState => ({
  playbookId: run.playbookId,
  status: run.status,
  stepIndex: run.stepIndex,
  inputs: run.inputs,
  asked: run.asked,
});

export class PlaybookService {
  constructor(private readonly deps: PlaybookServiceDeps) {}

  private get store(): Store {
    return this.deps.store;
  }

  /** 事务的内置变量（标题、细节、期限、截止）。 */
  private builtins(scope: Scope, matterId: string | null): Record<string, unknown> {
    const m = matterId ? this.store.matters.get(scope, matterId) : undefined;
    return {
      title: m?.title ?? '',
      detail: m?.detail ?? '',
      due: m?.dueAt ?? '',
      deadline: m?.deadlineAt ?? '',
      owner: '',
    };
  }

  /**
   * 启动剧本。needs 先用记忆自动填一遍，再决定要不要问主人。
   * memoryLookup 默认用关键词检索记忆的第一条。
   */
  start(
    scope: Scope,
    playbookId: string,
    opts: { matterId?: string | null; inputs?: Record<string, unknown>; memoryLookup?: (hint: string) => string | undefined } = {},
  ): { runId: string; action: NextAction; created: boolean } {
    const pb = this.deps.registry.get(playbookId);
    if (!pb) throw new Error(`没有剧本 ${playbookId}`);
    const existing = opts.matterId ? this.store.playbooks.runForMatter(scope, opts.matterId) : undefined;
    if (existing && existing.playbookId === playbookId) {
      return { runId: existing.id, action: this.action(scope, existing.id), created: false };
    }
    const lookup =
      opts.memoryLookup ??
      ((hint: string) => this.store.memories.search(scope, hint, 1)[0]?.content);
    const inputs = autofillNeeds(pb, opts.inputs ?? {}, lookup);
    const run = this.store.playbooks.createRun(scope, { playbookId, matterId: opts.matterId ?? null, inputs });
    if (opts.matterId) this.syncMatter(scope, opts.matterId, pb, toState(run), true);
    return { runId: run.id, action: this.action(scope, run.id), created: true };
  }

  /** 当前应该做什么。 */
  action(scope: Scope, runId: string): NextAction {
    const run = this.store.playbooks.getRun(runId);
    if (!run) return { type: 'done' };
    const pb = this.deps.registry.get(run.playbookId);
    if (!pb) return { type: 'done' };
    return nextAction(pb, toState(run), this.builtins(scope, run.matterId));
  }

  /** 主人回答了一个 need。 */
  answer(scope: Scope, runId: string, key: string, value: unknown): NextAction {
    return this.update(scope, runId, (_pb, s) => recordAnswer(s, key, value));
  }

  /** 一步做完。 */
  done(scope: Scope, runId: string): NextAction {
    return this.update(scope, runId, (pb, s) => completeStep(pb, s));
  }

  /** 进入等待（等外部回音 / 等主人决定）。 */
  wait(scope: Scope, runId: string): NextAction {
    return this.update(scope, runId, (_pb, s) => setWaiting(s));
  }

  /** 恢复运行（催办后、主人决定后）。 */
  continueRun(scope: Scope, runId: string): NextAction {
    return this.update(scope, runId, (_pb, s) => resume(s));
  }

  /**
   * 作废一次运行。
   * 这里用不到 scope：playbook_run 表本身不存 household_id，现在插一句“校验”反而是在骗人。
   * 要真按户隔离，得先给表加列并补迁移（已写进 docs/rounds/R05.md 待办）。
   */
  cancel(_scope: Scope, runId: string): void {
    const run = this.store.playbooks.getRun(runId);
    if (!run) return;
    this.store.playbooks.saveRun({ ...run, status: 'cancelled' });
  }

  private update(scope: Scope, runId: string, fn: (pb: Playbook, s: RunState) => RunState): NextAction {
    const run = this.store.playbooks.getRun(runId);
    if (!run) return { type: 'done' };
    const pb = this.deps.registry.get(run.playbookId);
    if (!pb) return { type: 'done' };
    const next = fn(pb, toState(run));
    this.store.playbooks.saveRun({ ...run, status: next.status, stepIndex: next.stepIndex, inputs: next.inputs, asked: next.asked });
    if (run.matterId) this.syncMatter(scope, run.matterId, pb, next, false);
    return nextAction(pb, next, this.builtins(scope, run.matterId));
  }

  /** 把剧本进度同步到事务：步骤清单、下一步、下一步时间、阶段。 */
  private syncMatter(scope: Scope, matterId: string, pb: Playbook, state: RunState, first: boolean): void {
    const m = this.store.matters.get(scope, matterId);
    if (!m) return;
    const action = nextAction(pb, state, this.builtins(scope, matterId));
    const steps = stepsForMatter(pb).map((s, i) => ({ ...s, done: i < state.stepIndex }));
    const nextTitle =
      action.type === 'done'
        ? null
        : action.type === 'ask'
          ? `问一下：${action.need.ask}`
          : action.step.title;
    const phase =
      action.type === 'decide' ? 'decide' : state.status === 'waiting' || action.type === 'wait' ? 'waiting' : 'active';
    // fields.steps 没有专门的更新方法：合并写回 fields（upsert 的 dedupeKey 路径）
    if (first || m.fields['steps'] === undefined || JSON.stringify(m.fields['steps']) !== JSON.stringify(steps)) {
      this.store.db
        .prepare('UPDATE matter SET fields_json = ?, updated_at = ? WHERE id = ?')
        .run(JSON.stringify({ ...m.fields, steps, playbook: pb.id }), (this.deps.now?.() ?? new Date()).toISOString(), m.id);
    }
    this.store.matters.patchLedger(scope, matterId, {
      playbookId: pb.id,
      nextAction: nextTitle,
      nextAt: null,
      phase: phase as 'active' | 'decide' | 'waiting',
    });
  }

  // -------------------------------------------------------------------------
  // 剧本起草（需求 8.5）
  // -------------------------------------------------------------------------

  /**
   * 同类事务（同 kind）第 3 次出现、且没有可用剧本时，起草一份草稿。
   * 草稿只记录在 playbook_draft，不会生效；由调用方用 matter_decide 请主人批准（approve 时才写文件）。
   * 返回新草稿（已存在待批草稿时返回 undefined）。
   */
  maybeDraft(scope: Scope, matter: { id: string; kind: string; title: string }): { id: string; yaml: string } | undefined {
    if (this.deps.registry.match({ kind: matter.kind, title: matter.title })) return undefined;
    if (this.store.playbooks.countMattersOfKind(scope, matter.kind) < 3) return undefined;
    const yaml = draftYaml(this.store.matters.list(scope, { kind: matter.kind, status: 'all', limit: 5 }), matter.kind);
    if (!yaml) return undefined;
    // 草稿必须本身合法，否则宁可不提
    try {
      parsePlaybook(yaml, `draft:${matter.kind}`);
    } catch {
      return undefined;
    }
    const draft = this.store.playbooks.proposeDraft(scope.householdId, matter.kind, yaml);
    return draft ? { id: draft.id, yaml: draft.yaml } : undefined;
  }
}

/** 从最近几件同类事务里归纳一份朴素的草稿：步骤取它们共有的步骤标题（没有则给通用三步）。 */
export function draftYaml(
  matters: ReadonlyArray<{ title: string; fields: Record<string, unknown> }>,
  kind: string,
): string | undefined {
  if (matters.length < 3) return undefined;
  const stepLists = matters.map((m) =>
    Array.isArray(m.fields['steps'])
      ? (m.fields['steps'] as Array<{ title?: unknown }>).map((s) => String(s.title ?? '')).filter(Boolean)
      : [],
  );
  const common = (stepLists[0] ?? []).filter((t) => stepLists.every((l) => l.includes(t)));
  const titles = common.length >= 2 ? common.slice(0, 6) : ['确认要办什么', '准备材料或信息', '办理', '确认办好并归档'];
  const kinds = ['确认', '准备', '办理', '归档'];
  const doc = {
    id: `draft_${kind.replace(/[^a-z0-9]/gi, '_').toLowerCase().slice(0, 30)}`.replace(/^draft_(\d)/, 'draft_k$1'),
    title: `${kind} 事务`,
    kinds: [kind],
    keywords: [],
    needs: [],
    steps: titles.map((t, i) => ({
      id: `s${i + 1}`,
      title: t.slice(0, 40),
      kind: i === titles.length - 1 ? 'handoff' : 'auto',
      hint: `${kinds[i] ?? '处理'}：{{title}}`,
      tools: [],
    })),
    version: 1,
  };
  return stringifyYaml(doc);
}
