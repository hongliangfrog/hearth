import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import type { PlaybookDraft, Scope, Store } from '@hearth/store';
import type { NextAction } from './runner.js';
import type { PlaybookRegistry } from './registry.js';
import { parsePlaybook } from './registry.js';
import type { PlaybookService } from './service.js';

/*
 * 剧本服务适配器（docs/R05_PLAN.md W3.2）。
 *
 * 依赖方向：playbooks 和 mcp-server 都只依赖 store，二者平级，所以这里**不 import**
 * `@hearth/mcp-server` 的 PlaybookServices 类型，而是自己声明一份同形状的窄接口。
 * TypeScript 是结构化类型：形状一致就能直接注入。真正的校验发生在
 * `apps/hearthd/src/bootstrap.ts` 的 `tools.setServices({ playbooks: adaptPlaybooks(...) })`
 * 处——那一行的参数类型就是 mcp-server 的 PlaybookServices，形状对不上会编译报错。
 *
 * 写文件只在"主人批准草稿"这一条路径上发生（`decideDraft`），文件名取自草稿内
 * 已按 schema 校验过的 `id`（`^[a-z][a-z0-9_]{1,40}$`），不拼接任何外部输入。
 */

/** 剧本下一步的可序列化形状。字段与 mcp-server 的 `PlaybookAction` 保持一致。 */
export interface PlaybookActionWire {
  type: 'ask' | 'do' | 'wait' | 'decide' | 'handoff' | 'done';
  text?: string;
  key?: string;
  stepId?: string;
  title?: string;
  days?: number;
  options?: string[];
}

export interface PlaybookServicesWire {
  list(): Array<{ id: string; title: string; example?: string }>;
  match(input: { kind?: string | null; title: string; detail?: string | null }): { id: string; title: string } | undefined;
  start(
    scope: Scope,
    id: string,
    o: { matterId?: string; inputs?: Record<string, unknown> },
  ): { runId: string; created: boolean; action: PlaybookActionWire };
  answer(scope: Scope, runId: string, key: string, value: string): PlaybookActionWire;
  stepDone(scope: Scope, runId: string): PlaybookActionWire;
  wait(scope: Scope, runId: string): PlaybookActionWire;
  cancel(scope: Scope, runId: string): void;
  pendingDrafts(householdId: string): Array<{ id: string; kind: string; steps: number }>;
  decideDraft(
    scope: Scope,
    draftId: string,
    approve: boolean,
  ): { ok: boolean; file?: string; error?: string };
}

/**
 * `NextAction` → 扁平结构。分支必须与 `runner.ts` 的联合类型一一对应：
 * 新增分支时这里的 `never` 兜底会编译报错，避免漏掉一种动作。
 */
export function toWireAction(a: NextAction): PlaybookActionWire {
  switch (a.type) {
    case 'ask':
      return { type: 'ask', text: a.question, key: a.need.key };
    case 'do':
      return { type: 'do', text: a.prompt, stepId: a.step.id, title: a.step.title };
    case 'wait':
      return {
        type: 'wait',
        text: a.prompt,
        stepId: a.step.id,
        title: a.step.title,
        days: a.days,
      };
    case 'decide':
      return {
        type: 'decide',
        text: a.question,
        stepId: a.step.id,
        title: a.step.title,
        options: a.options,
      };
    case 'handoff':
      return { type: 'handoff', text: a.prompt, stepId: a.step.id, title: a.step.title };
    case 'done':
      return { type: 'done' };
    default: {
      const exhaust: never = a;
      throw new Error(`未知的剧本动作：${JSON.stringify(exhaust)}`);
    }
  }
}

export interface AdaptPlaybooksDeps {
  service: PlaybookService;
  registry: PlaybookRegistry;
  store: Store;
  /** 批准后的剧本写到哪个目录（一般就是 registry 的目录，也是配置里的 configDir/playbooks） */
  draftDir: string;
}

export function adaptPlaybooks(deps: AdaptPlaybooksDeps): PlaybookServicesWire {
  const { service, registry, store, draftDir } = deps;

  return {
    list: () =>
      registry
        .list()
        .map((p) => ({ id: p.id, title: p.title, ...(p.example ? { example: p.example } : {}) }))
        .sort((a, b) => a.id.localeCompare(b.id)),

    match: (input) => {
      const p = registry.match(input);
      return p ? { id: p.id, title: p.title } : undefined;
    },

    start: (scope, id, o) => {
      const r = service.start(scope, id, { matterId: o.matterId ?? null, inputs: o.inputs });
      return { runId: r.runId, created: r.created, action: toWireAction(r.action) };
    },

    answer: (scope, runId, key, value) => toWireAction(service.answer(scope, runId, key, value)),
    stepDone: (scope, runId) => toWireAction(service.done(scope, runId)),
    wait: (scope, runId) => toWireAction(service.wait(scope, runId)),
    cancel: (scope, runId) => service.cancel(scope, runId),

    pendingDrafts: (householdId) => {
      const rows: PlaybookDraft[] = store.playbooks.drafts(householdId, 'proposed');
      return rows
        .map((d: PlaybookDraft) => ({ id: d.id, kind: d.kind, steps: stepCount(d.yaml) }))
        .filter((d) => d.steps > 0);
    },

    decideDraft: (scope, draftId, approve) => {
      // 按家庭列草稿再按 id 筛：既不依赖 id 全局唯一，也挡住“猜到别家草稿 id 就替人决定”
      const draft: PlaybookDraft | undefined = store.playbooks
        .drafts(scope.householdId, 'proposed')
        .find((d: PlaybookDraft) => d.id === draftId);
      if (!draft) return { ok: false, error: '没有这份待批草稿' };

      if (!approve) {
        store.playbooks.decideDraft(draftId, 'rejected');
        return { ok: true };
      }

      // 草稿必须自己合法才允许落地：付款 / 签署一类硬限制步骤写成 auto 会被 schema 拒绝
      let playbook;
      try {
        playbook = parsePlaybook(draft.yaml, `draft:${draftId}`);
      } catch (err) {
        return { ok: false, error: err instanceof Error ? err.message : String(err) };
      }

      const file = join(draftDir, `${playbook.id}.yaml`);
      if (existsSync(file) && readFileSync(file, 'utf8') !== draft.yaml) {
        return { ok: false, error: `已有同名剧本 ${playbook.id}，请先手工合并` };
      }

      try {
        mkdirSync(draftDir, { recursive: true });
        writeFileSync(file, draft.yaml, 'utf8');
      } catch (err) {
        return { ok: false, error: `写入失败：${err instanceof Error ? err.message : String(err)}` };
      }

      store.playbooks.decideDraft(draftId, 'approved');
      registry.load(); // 让新剧本立刻可用，不必等目录监听的 1 秒防抖
      return { ok: true, file: `${playbook.id}.yaml` };
    },
  };
}

/** 草稿里的步骤数；解析不出来（非法 YAML）返回 0，调用方据此跳过。 */
function stepCount(yaml: string): number {
  try {
    return parsePlaybook(yaml, 'draft').steps.length;
  } catch {
    return 0;
  }
}
