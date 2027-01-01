import { createHash } from 'node:crypto';
import { sanitizeText } from '@hearth/core';
import type { Logger } from '@hearth/core';
import type { Scope, Store, Suggestion, SuggestionWrite } from '@hearth/store';
import { DEFAULT_BUDGET, assignChannels, nextWeight, scoreOf } from './score.js';
import type { Budget } from './score.js';

/*
 * 候选池服务（EVOLUTION_DESIGN §4.5）。
 * 卡片、洞察、专家建议、截止、探测器、管家推送都 offer() 进池；
 * 排序器决定去 push / today / brief / hold。探测器和新代码不许绕过这里直接推送。
 */
export type PushFn = (scope: Scope, s: Suggestion) => Promise<boolean> | boolean;

export interface TodayView {
  top: Suggestion[];
  more: number;
}

export const fingerprintFor = (origin: string, key: string): string =>
  createHash('sha256').update(`${origin}|${key}`).digest('hex').slice(0, 16);

export class SuggestionService {
  constructor(
    private readonly store: Store,
    private readonly logger: Logger,
    private readonly push: PushFn,
    private readonly now: () => Date = () => new Date(),
    private readonly budgetOf: (scope: Scope) => Budget = () => ({ ...DEFAULT_BUDGET }),
  ) {}

  /** 进池 → 打分 → 分配渠道 → 需要推送的立刻推。返回最终渠道。 */
  async offer(scope: Scope, w: Omit<SuggestionWrite, 'fingerprint'> & { key: string }): Promise<Suggestion> {
    const { key, ...rest } = w;
    const { suggestion } = this.store.suggestions.upsert(scope, {
      ...rest,
      title: sanitizeText(rest.title),
      fingerprint: fingerprintFor(rest.origin, key),
    });
    this.rerank(scope);
    const fresh = this.store.suggestions.get(scope, suggestion.id) ?? suggestion;
    if (fresh.channel === 'push' && fresh.status === 'pending') {
      try {
        const ok = await this.push(scope, fresh);
        if (ok) this.store.suggestions.setStatus(scope, fresh.id, 'shown');
      } catch (err) {
        this.logger.warn({ err: String(err) }, '候选池推送失败');
      }
    }
    return this.store.suggestions.get(scope, fresh.id) ?? fresh;
  }

  /**
   * 记一条“已经推过”的项（截止兜底自己推送，这里只入池记账，占用推送预算，不重复推送）。
   * 截止兜底永远先于预算：due / 1d 节点 mustPush，不被挤掉。
   */
  recordPushed(scope: Scope, w: Omit<SuggestionWrite, 'fingerprint'> & { key: string }): Suggestion {
    const { key, ...rest } = w;
    const { suggestion } = this.store.suggestions.upsert(scope, {
      ...rest,
      title: sanitizeText(rest.title),
      fingerprint: fingerprintFor(rest.origin, key),
    });
    this.store.suggestions.setRank(suggestion.id, 1, 'push');
    this.store.suggestions.setStatus(scope, suggestion.id, 'shown');
    return this.store.suggestions.get(scope, suggestion.id) ?? suggestion;
  }

  /** 重新给池里所有未处理项打分并分配渠道。 */
  rerank(scope: Scope): void {
    const now = this.now();
    const live = this.store.suggestions.live(scope);
    const ranked = live.map((s) => {
      const weight = this.store.suggestions.weight(scope, s.origin, s.category);
      return { s, score: scoreOf(s, weight, now) };
    });
    const dayStart = new Date(now);
    dayStart.setHours(0, 0, 0, 0);
    const pushed = this.store.suggestions.pushedSince(scope, dayStart.toISOString());
    // 已推过的占预算，不再参与重新分配
    const pending = ranked.filter((r) => r.s.status === 'pending' || r.s.channel !== 'push');
    const channels = assignChannels(
      pending.map((r) => ({ id: r.s.id, score: r.score, mustPush: r.s.mustPush, dueAt: r.s.dueAt })),
      this.budgetOf(scope),
      pushed,
    );
    for (const r of ranked) {
      const ch = channels.get(r.s.id) ?? r.s.channel;
      this.store.suggestions.setRank(r.s.id, r.score, ch);
    }
  }

  /** 今天页：核心 3 件 + 还有多少条不急的。 */
  today(scope: Scope): TodayView {
    this.rerank(scope);
    const budget = this.budgetOf(scope);
    const top = this.store.suggestions.byChannel(scope, 'today', budget.today);
    const more = this.store.suggestions.byChannel(scope, 'brief', 200).length;
    for (const s of top) if (s.status === 'pending') this.store.suggestions.setStatus(scope, s.id, 'shown');
    // 返回标成 shown 之后的最新状态：调用方不该拿到一批「已经展示了却还写着 pending」的条目
    const fresh = top.map((s) => this.store.suggestions.get(scope, s.id) ?? s);
    return { top: fresh, more };
  }

  /** 每日简报用：brief 渠道的条目。 */
  brief(scope: Scope, limit = 10): Suggestion[] {
    return this.store.suggestions.byChannel(scope, 'brief', limit);
  }

  feedback(scope: Scope, id: string, verdict: 'useful' | 'useless' | 'mute' | 'acted'): boolean {
    const s = this.store.suggestions.get(scope, id);
    if (!s) return false;
    if (verdict === 'acted') return this.store.suggestions.setStatus(scope, id, 'acted');
    const w = this.store.suggestions.weight(scope, s.origin, s.category);
    this.store.suggestions.setWeight(scope, s.origin, s.category, nextWeight(w, verdict));
    this.store.suggestions.setStatus(scope, id, verdict === 'mute' ? 'muted' : 'dismissed', verdict);
    this.rerank(scope);
    return true;
  }
}
