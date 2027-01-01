import type { Playbook, PlaybookNeed, PlaybookStep } from './schema.js';

/*
 * PlaybookRunner（需求 8.3、7.1、7.2）：驱动一个事务按剧本走下去。
 *
 * 这里只有"状态机"——给定剧本 + 当前运行状态 + 事件，算出下一步该做什么（纯函数，可测）。
 * 对存储和工具的读写由 service.ts 完成；执行动作本身仍然由管家（模型）通过工具管线完成，
 * 所以授权、放手档位、审计一个都不会被绕过。
 *
 * "needs 只问一次"：每个 need 要么从记忆 / 已有事实里拿到答案，要么向主人问一次；
 * 问过（asked 里有）的 need 不会再问，哪怕主人没回答——改为在步骤提示里标注"信息缺失，请按常识处理并说明"。
 */

export type RunStatus = 'running' | 'waiting' | 'done' | 'failed' | 'cancelled';

export interface RunState {
  playbookId: string;
  status: RunStatus;
  /** 当前步骤下标（0 起）；全部完成时等于 steps.length */
  stepIndex: number;
  /** 已收集的信息（need.key → 值） */
  inputs: Record<string, unknown>;
  /** 已经问过主人的 need.key */
  asked: string[];
}

export type NextAction =
  | { type: 'ask'; need: PlaybookNeed; question: string }
  | { type: 'do'; step: PlaybookStep; index: number; prompt: string }
  | { type: 'wait'; step: PlaybookStep; index: number; days: number; prompt: string }
  | { type: 'decide'; step: PlaybookStep; index: number; question: string; options: string[] }
  | { type: 'handoff'; step: PlaybookStep; index: number; prompt: string }
  | { type: 'done' };

/** 填充 {{key}} 占位符。缺失的键显示为"（未提供）"，而不是留下花括号。 */
export function fillTemplate(text: string, vars: Record<string, unknown>): string {
  return text.replace(/\{\{([a-z][a-z0-9_]*)\}\}/g, (_m, k: string) => {
    const v = vars[k];
    return v === undefined || v === null || v === '' ? '（未提供）' : String(v);
  });
}

/** 还没有答案、也没问过的 need，按声明顺序。 */
export function pendingNeeds(pb: Playbook, state: Pick<RunState, 'inputs' | 'asked'>): PlaybookNeed[] {
  return pb.needs.filter((n) => state.inputs[n.key] === undefined && !state.asked.includes(n.key));
}

/** 用记忆 / 事务字段自动填 need（命中就不用问主人）。memoryLookup 返回文本则采纳。 */
export function autofillNeeds(
  pb: Playbook,
  inputs: Record<string, unknown>,
  memoryLookup: (hint: string) => string | undefined,
): Record<string, unknown> {
  const out = { ...inputs };
  for (const n of pb.needs) {
    if (out[n.key] !== undefined || !n.memoryHint) continue;
    const found = memoryLookup(n.memoryHint);
    if (found) out[n.key] = found;
  }
  return out;
}

/**
 * 计算下一步动作。
 * - 还有没问过的 need → 先问（一次只问一个，避免一口气抛一堆问题）；
 * - 否则取当前步骤，按 kind 转成动作；
 * - 已越过最后一步 → done。
 */
export function nextAction(pb: Playbook, state: RunState, builtins: Record<string, unknown> = {}): NextAction {
  if (state.status === 'done' || state.status === 'cancelled' || state.status === 'failed') return { type: 'done' };

  const need = pendingNeeds(pb, state)[0];
  if (need) {
    const opts = need.type === 'choice' && need.choices ? `（${need.choices.join(' / ')}）` : '';
    return { type: 'ask', need, question: `${need.ask}${opts}` };
  }

  const step = pb.steps[state.stepIndex];
  if (!step) return { type: 'done' };
  const vars = { ...builtins, ...state.inputs };
  const missing = pb.needs.filter((n) => state.inputs[n.key] === undefined).map((n) => n.key);
  const hint = fillTemplate(step.hint ?? step.title, vars);
  const prompt = missing.length
    ? `${hint}\n（信息缺失：${missing.join('、')}；请按常识处理并在回复里说明做了什么假设）`
    : hint;

  switch (step.kind) {
    case 'auto':
      return { type: 'do', step, index: state.stepIndex, prompt };
    case 'wait':
      return { type: 'wait', step, index: state.stepIndex, days: step.waitDays ?? 3, prompt };
    case 'decide':
      return {
        type: 'decide',
        step,
        index: state.stepIndex,
        question: fillTemplate(step.question ?? step.title, vars),
        options: step.options ?? [],
      };
    case 'handoff':
      return { type: 'handoff', step, index: state.stepIndex, prompt };
  }
}

/** 一步做完：前进到下一步；全部做完时标记 done。返回新状态（不修改入参）。 */
export function completeStep(pb: Playbook, state: RunState): RunState {
  const nextIndex = state.stepIndex + 1;
  return nextIndex >= pb.steps.length
    ? { ...state, stepIndex: pb.steps.length, status: 'done' }
    : { ...state, stepIndex: nextIndex, status: 'running' };
}

/** 收到主人的回答：记下，并把该 need 标记为已问。 */
export function recordAnswer(state: RunState, key: string, value: unknown): RunState {
  return {
    ...state,
    inputs: { ...state.inputs, [key]: value },
    asked: state.asked.includes(key) ? state.asked : [...state.asked, key],
  };
}

/** 向主人问过（无论有没有回答）：之后不再问。 */
export function markAsked(state: RunState, key: string): RunState {
  return state.asked.includes(key) ? state : { ...state, asked: [...state.asked, key] };
}

/** 进入等待（等外部回音 / 等主人决定）。 */
export function setWaiting(state: RunState): RunState {
  return { ...state, status: 'waiting' };
}

/** 恢复运行（催办后、主人决定后）。 */
export function resume(state: RunState): RunState {
  return state.status === 'waiting' ? { ...state, status: 'running' } : state;
}

/** 由步骤生成事务的步骤清单（matter.fields.steps）。 */
export function stepsForMatter(pb: Playbook): Array<{ title: string; done: boolean }> {
  return pb.steps.slice(0, 6).map((s) => ({ title: s.title, done: false }));
}

/**
 * 步骤的到期时间：事务有截止时，用"截止 − dueOffsetDays"；没有偏移或没有截止返回 undefined。
 */
export function stepDueAt(step: PlaybookStep, deadlineIso: string | null): string | undefined {
  if (!deadlineIso || step.dueOffsetDays === undefined) return undefined;
  const t = Date.parse(deadlineIso);
  if (Number.isNaN(t)) return undefined;
  return new Date(t - step.dueOffsetDays * 86_400_000).toISOString();
}
