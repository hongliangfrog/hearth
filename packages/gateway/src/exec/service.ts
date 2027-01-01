import type { Logger } from '@hearth/core';
import type { ExecLevel, ExecPlan, ExecPlanStatus, ExecStep, ExecStepInput, Scope, Store } from '@hearth/store';
import { defaultWaitMs, judgeEvidence } from './evidence.js';

/*
 * 执行编排（EVOLUTION_DESIGN §4.7）。
 * 状态机：planned → awaiting_confirm → running → awaiting_evidence → done
 *                     └→ cancelled        └→ failed      └→ unconfirmed（超时没拿到证据）
 * 办没办成以“证据”为准，不以“指令下发成功”为准；拿不到证据就如实标 unconfirmed。
 */
export interface ExecDeps {
  /** 执行一步（下发手机能力 / 调工具）；返回结果文字，抛错即失败 */
  run(scope: Scope, step: ExecStep): Promise<string>;
  /** 取证：返回证据原文（日历回读、发件箱、读屏文字…）；取不到返回 null */
  observe(scope: Scope, step: ExecStep): Promise<string | null>;
  /** L3 动作需要手机生物识别确认；返回 true 表示已确认 */
  confirmL3?(scope: Scope, plan: ExecPlan): Promise<boolean>;
  /** 通知主人（回执条 / 通知） */
  notify?(scope: Scope, text: string): void;
}

const LEVEL_ORDER: ExecLevel[] = ['L0', 'L1', 'L2', 'L3'];
export const maxLevel = (a: ExecLevel, b: ExecLevel): ExecLevel =>
  LEVEL_ORDER.indexOf(a) >= LEVEL_ORDER.indexOf(b) ? a : b;

/** 允许的状态转换（状态机单测用）。 */
export const TRANSITIONS: Record<ExecPlanStatus, ExecPlanStatus[]> = {
  planned: ['awaiting_confirm', 'running', 'cancelled'],
  awaiting_confirm: ['running', 'cancelled'],
  running: ['awaiting_evidence', 'done', 'failed', 'unconfirmed'],
  awaiting_evidence: ['running', 'done', 'unconfirmed', 'failed'],
  done: [],
  unconfirmed: [],
  failed: [],
  cancelled: [],
};
export const canTransition = (from: ExecPlanStatus, to: ExecPlanStatus): boolean =>
  from === to || TRANSITIONS[from].includes(to);

export class ExecService {
  constructor(
    private readonly store: Store,
    private readonly logger: Logger,
    private readonly deps: ExecDeps,
    private readonly now: () => Date = () => new Date(),
  ) {}

  private move(scope: Scope, plan: ExecPlan, to: ExecPlanStatus, error?: string): void {
    if (!canTransition(plan.status, to)) {
      this.logger.warn({ from: plan.status, to }, '执行计划非法状态转换，已忽略');
      return;
    }
    this.store.exec.setStatus(scope, plan.id, to, error);
  }

  /** 建计划。level 取各步里最高的；L0 只提醒不执行。 */
  plan(
    scope: Scope,
    input: { matterId?: string | null; title: string; level: ExecLevel; steps: ExecStepInput[] },
  ): ExecPlan {
    return this.store.exec.create(scope, input);
  }

  /** 主人确认（L1 及以上在 awaiting_confirm 停下）。L3 需要生物识别。 */
  async confirm(scope: Scope, planId: string): Promise<ExecPlan | undefined> {
    const plan = this.store.exec.get(scope, planId);
    if (!plan) return undefined;
    if (plan.level === 'L3' && this.deps.confirmL3) {
      const ok = await this.deps.confirmL3(scope, plan);
      if (!ok) return plan;
    }
    return this.advance(scope, planId, true);
  }

  cancel(scope: Scope, planId: string): void {
    const plan = this.store.exec.get(scope, planId);
    if (plan) this.move(scope, plan, 'cancelled');
  }

  /** 写后必读：读不到说明库内状态异常，宁可抛错也不带 undefined 推进状态机。 */
  private mustGet(scope: Scope, planId: string): ExecPlan {
    const p = this.store.exec.get(scope, planId);
    if (!p) throw new Error(`执行计划不存在：${planId}`);
    return p;
  }

  /**
   * 推进：未确认的 L1+ 停在 awaiting_confirm；否则依次执行各步，
   * 每步执行后立刻尝试取证，取不到就进 awaiting_evidence 由 sweep 定时再取。
   */
  async advance(scope: Scope, planId: string, confirmed = false): Promise<ExecPlan | undefined> {
    let plan = this.store.exec.get(scope, planId);
    if (!plan) return undefined;
    if (plan.status === 'planned' && plan.level !== 'L0' && plan.level !== 'L2' && !confirmed) {
      this.move(scope, plan, 'awaiting_confirm');
      return this.store.exec.get(scope, planId);
    }
    if (plan.status === 'planned' || plan.status === 'awaiting_confirm') this.move(scope, plan, 'running');
    plan = this.mustGet(scope, planId);
    for (const step of plan.steps) {
      if (step.status === 'done') continue;
      if (step.status === 'awaiting_evidence') {
        const settled = await this.checkStep(scope, step);
        if (!settled) {
          this.move(scope, this.mustGet(scope, planId), 'awaiting_evidence');
          return this.store.exec.get(scope, planId);
        }
        continue;
      }
      if (step.status === 'failed' || step.status === 'unconfirmed') break;
      this.store.exec.updateStep(step.id, { status: 'running', started: true });
      let result: string;
      try {
        result = await this.deps.run(scope, step);
      } catch (err) {
        this.store.exec.updateStep(step.id, { status: 'failed', resultText: String(err).slice(0, 200), finished: true });
        this.move(scope, this.mustGet(scope, planId), 'failed', String(err).slice(0, 200));
        this.deps.notify?.(scope, `「${plan.title}」没办成：${step.title}`);
        return this.store.exec.get(scope, planId);
      }
      const wait = Number((step.args['__waitMs'] as number | undefined) ?? defaultWaitMs(step.evidenceKind));
      this.store.exec.updateStep(step.id, {
        status: 'awaiting_evidence',
        resultText: result.slice(0, 500),
        deadlineAt: new Date(this.now().getTime() + wait).toISOString(),
      });
      const fresh = this.mustGet(scope, planId).steps.find((s) => s.id === step.id) ?? (() => { throw new Error(`执行步骤不存在：${step.id}`); })();
      const settled = await this.checkStep(scope, fresh);
      if (!settled) {
        this.move(scope, this.mustGet(scope, planId), 'awaiting_evidence');
        return this.store.exec.get(scope, planId);
      }
    }
    return this.finish(scope, planId);
  }

  /** 取一次证；已有结论返回 true（done 或 unconfirmed），仍在等返回 false。 */
  private async checkStep(scope: Scope, step: ExecStep): Promise<boolean> {
    let observed: string | null = null;
    try {
      observed = await this.deps.observe(scope, step);
    } catch (err) {
      this.logger.warn({ err: String(err) }, '取证失败');
    }
    const j = judgeEvidence(step.evidenceKind, step.evidenceArg, observed);
    if (j.ok) {
      this.store.exec.updateStep(step.id, { status: 'done', evidenceText: j.text, finished: true });
      return true;
    }
    const overdue = step.deadlineAt !== null && Date.parse(step.deadlineAt) <= this.now().getTime();
    if (overdue) {
      this.store.exec.updateStep(step.id, { status: 'unconfirmed', evidenceText: j.text, finished: true });
      return true;
    }
    this.store.exec.updateStep(step.id, { evidenceText: j.text });
    return false;
  }

  private finish(scope: Scope, planId: string): ExecPlan | undefined {
    const plan = this.store.exec.get(scope, planId);
    if (!plan) return undefined;
    if (plan.steps.every((s) => s.status === 'done')) {
      this.move(scope, plan, 'done');
      this.deps.notify?.(scope, `「${plan.title}」已办结`);
    } else if (plan.steps.some((s) => s.status === 'unconfirmed')) {
      this.move(scope, plan, 'unconfirmed');
      this.deps.notify?.(scope, `「${plan.title}」没有拿到办成的证据，请你确认一下`);
    }
    return this.store.exec.get(scope, planId);
  }

  /** 主人在通知上点“已办好”：给 owner_confirm / 其他等证据的步骤补证。 */
  async ownerConfirm(scope: Scope, planId: string): Promise<ExecPlan | undefined> {
    const plan = this.store.exec.get(scope, planId);
    if (!plan) return undefined;
    for (const s of plan.steps) {
      if (s.status === 'awaiting_evidence' || s.status === 'unconfirmed') {
        this.store.exec.updateStep(s.id, { status: 'done', evidenceText: '主人确认已办好', finished: true });
      }
    }
    const cur = this.mustGet(scope, planId);
    if (cur.status === 'unconfirmed') this.store.exec.setStatus(scope, planId, 'done');
    else if (cur.status === 'awaiting_evidence') this.move(scope, cur, 'running');
    return this.advance(scope, planId);
  }

  /** 定时扫描：对所有等证据的计划再取证 / 超时判“未确认”。 */
  async sweep(): Promise<number> {
    let n = 0;
    for (const { scope, plan } of this.store.exec.awaitingEvidence()) {
      if (plan.status !== 'awaiting_evidence') continue;
      await this.advance(scope, plan.id, true);
      n++;
    }
    return n;
  }
}
