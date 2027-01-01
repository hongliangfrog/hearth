import type { Logger } from '@hearth/core';
import type { Scope, Store } from '@hearth/store';
import { runLlmExtract } from '../facts/llm-extract.js';
import type { ExtractTextCall } from '../facts/llm-extract.js';
import type { FactService } from '../facts/service.js';
import { detectAll } from './detectors.js';
import type { SuggestionService } from './service.js';
import type { ExecService } from '../exec/service.js';

/*
 * 演化阶段的定时工作（由调度循环每分钟调一次 tick；内部自己判断该不该跑）：
 *   - 每 5 分钟：LLM 补抽待处理事件；执行计划取证 / 超时扫描
 *   - 每天 06:30：探测器 → 只走 SuggestionService.offer（不直接推送）
 *   - 每周一 08:00：账本体检（最多 3 条，进候选池）
 *   - 每天：到回看时间的决策提醒；过期的 life_event 清理
 */
export interface EvolutionJobDeps {
  store: Store;
  logger: Logger;
  facts: FactService;
  rank: SuggestionService;
  exec?: ExecService;
  think?: ExtractTextCall;
  members: () => Scope[];
  notifyOwner: (scope: Scope, title: string, body: string) => void;
  now?: () => Date;
}

const HM = (d: Date) => d.getHours() * 60 + d.getMinutes();

export class EvolutionJobs {
  private lastFast = 0;
  private lastDaily = '';
  private lastWeekly = '';

  constructor(private readonly d: EvolutionJobDeps) {}

  async tick(): Promise<void> {
    const now = (this.d.now ?? (() => new Date()))();
    const day = now.toISOString().slice(0, 10);
    if (now.getTime() - this.lastFast >= 5 * 60_000) {
      this.lastFast = now.getTime();
      await this.fast();
    }
    if (HM(now) >= 6 * 60 + 30 && this.lastDaily !== day) {
      this.lastDaily = day;
      await this.daily(now);
    }
    if (now.getDay() === 1 && HM(now) >= 8 * 60 && this.lastWeekly !== day) {
      this.lastWeekly = day;
      await this.weekly();
    }
  }

  private async fast(): Promise<void> {
    try {
      await this.d.exec?.sweep();
      if (this.d.think) {
        for (const scope of this.d.members()) {
          await runLlmExtract(
            { store: this.d.store, facts: this.d.facts, logger: this.d.logger, think: this.d.think },
            scope,
          );
        }
      }
    } catch (err) {
      this.d.logger.warn({ err: String(err) }, '演化定时工作（快）失败');
    }
  }

  async daily(now: Date): Promise<void> {
    const { store, rank, logger } = this.d;
    try {
      store.lifeEvents.purgeExpired();
      for (const scope of this.d.members()) {
        const facts = store.facts.list(scope, { limit: 200 });
        for (const c of detectAll(facts, now)) {
          // 探测器只入池，不直接推送
          await rank.offer(scope, {
            key: c.key,
            origin: c.origin,
            category: c.category,
            title: c.title,
            loss: c.loss,
            dueAt: c.dueAt ?? null,
            confidence: c.confidence,
            interrupt: c.interrupt,
            payload: c.payload,
          });
        }
        // 到回看时间的决策
        for (const due of store.memos.dueForFollowup(now.toISOString())) {
          if (due.scope.memberId !== scope.memberId) continue;
          await rank.offer(scope, {
            key: `decision-followup:${due.id}`,
            origin: 'detector',
            category: 'decision',
            title: '之前做的决定，效果怎么样了？回来填一下结果',
            loss: 2,
            confidence: 0.9,
            interrupt: 2,
            payload: { decisionId: due.id },
          });
        }
      }
    } catch (err) {
      logger.warn({ err: String(err) }, '每日探测失败');
    }
  }

  async weekly(): Promise<void> {
    const { facts, rank, logger } = this.d;
    try {
      for (const scope of this.d.members()) {
        for (const issue of facts.audit(scope)) {
          await rank.offer(scope, {
            key: `audit:${issue.factId}:${issue.kind}`,
            origin: 'detector',
            category: 'audit',
            title: issue.text,
            loss: 2,
            confidence: 0.8,
            interrupt: 1,
            payload: { factId: issue.factId, kind: issue.kind },
          });
        }
      }
    } catch (err) {
      logger.warn({ err: String(err) }, '账本体检失败');
    }
  }
}
