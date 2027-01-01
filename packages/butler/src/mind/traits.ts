/*
 * 用户模型推断（需求 26.3）：每日一次，把近 30 天的证据摘要交给思考档模型，推断偏好、作息、决策风格。
 * - 把握 ≥ 0.8 的生成一条“我注意到……要记下来吗？”的待确认；
 * - 主人否认过的（rejected）不再推断（作为负样本给模型）；
 * - 主人确认过的不会被推断覆盖。
 */
import { formatLocal } from '@hearth/core';
import type { Scope, Store, TraitKind, UserTrait } from '@hearth/store';
import type { Complete } from '../smart-extract.js';
import { extractJson } from './json.js';

const DAY = 86_400_000;
const KINDS: readonly TraitKind[] = ['preference', 'routine', 'decision_style', 'relation', 'goal', 'fact'];

export interface TraitMinerDeps {
  store: Store;
  timezone: string;
  complete: Complete;
  now?: () => Date;
  /** 请主人确认的门槛 */
  askThreshold?: number;
}

export class TraitMiner {
  constructor(private readonly deps: TraitMinerDeps) {}

  /** 证据摘要（可测）：选择、反馈、作息、截图、对话中的说法。 */
  evidence(scope: Scope): string {
    const { store, timezone } = this.deps;
    const now = (this.deps.now ?? (() => new Date()))();
    const from = new Date(now.getTime() - 30 * DAY);
    const lines: string[] = [];
    const memos = store.memos.recent(scope, 20).filter((m) => m.chosenOption);
    if (memos.length) {
      lines.push('【主人做过的选择】');
      for (const m of memos) {
        const memo = m.memo as { goal?: string; options?: Array<{ id: string; title: string; cost?: string }>; recommend?: string };
        const chosen = memo.options?.find((o) => o.id === m.chosenOption);
        lines.push(`- ${memo.goal ?? ''}：选了「${chosen?.title ?? m.chosenOption}」${chosen?.cost ? `（${chosen.cost}）` : ''}${memo.recommend && memo.recommend !== m.chosenOption ? '，没选管家推荐的' : ''}${m.chosenNote ? `，理由：${m.chosenNote}` : ''}`);
      }
    }
    const journal = store.journal.list(scope, from, now, 300);
    const hours = new Map<number, number>();
    for (const j of journal) {
      if (!j.actor?.startsWith('member:')) continue;
      const h = Number(formatLocal(new Date(j.createdAt), timezone).slice(11, 13));
      hours.set(h, (hours.get(h) ?? 0) + 1);
    }
    if (hours.size) {
      lines.push('【主人亲自操作的时段（次数）】');
      lines.push([...hours.entries()].sort((a, b) => a[0] - b[0]).map(([h, n]) => `${h}点:${n}`).join(' '));
    }
    const txns = store.finance.list(scope, from, now, 500).filter((t) => t.direction === 'out');
    if (txns.length) {
      const byMerchant = new Map<string, number>();
      for (const t of txns) if (t.merchant) byMerchant.set(t.merchant, (byMerchant.get(t.merchant) ?? 0) + 1);
      lines.push('【常去的商户（次数）】');
      lines.push([...byMerchant.entries()].sort((a, b) => b[1] - a[1]).slice(0, 12).map(([m, n]) => `${m}:${n}`).join(' '));
    }
    const mems = store.memories.search(scope, '', 30);
    if (mems.length) {
      lines.push('【主人说过、管家记下的】');
      for (const m of mems) lines.push(`- ${m.content.slice(0, 80)}`);
    }
    const media = store.media.recentTexts(scope, 30, now).slice(0, 10);
    if (media.length) {
      lines.push('【近期截图要点（外部资料）】');
      for (const t of media) lines.push(`- ${t.text.replace(/\s+/g, ' ').slice(0, 100)}`);
    }
    return lines.join('\n');
  }

  async mine(scope: Scope, signal: AbortSignal): Promise<UserTrait[]> {
    const { store } = this.deps;
    const ev = this.evidence(scope);
    if (ev.length < 40) return [];
    const existing = store.traits.list(scope);
    const known = existing
      .filter((t) => t.status !== 'rejected')
      .map((t) => `${t.kind}·${t.key}=${JSON.stringify(t.value)}${t.status === 'confirmed' ? '（已确认）' : ''}`)
      .join('\n');
    const rejected = existing.filter((t) => t.status === 'rejected').map((t) => `${t.kind}·${t.key}`).join('、');
    const prompt = [
      '[hearth:private]',
      '你是这个家的管家，正在整理“对主人的了解”。根据下面近 30 天的证据，推断主人稳定的偏好、作息、决策风格、关系与目标。',
      '要求：只写有多条证据支撑的；key 用简短稳定的主题词（如“订酒店”“起床时间”“价格敏感度”）；value 一句话；confidence 0~1 反映证据强度；evidence 写依据。',
      `已经知道的（不要重复，除非有新证据要更新）：\n${known || '（无）'}`,
      `主人否认过、不要再推断的：${rejected || '（无）'}`,
      '只输出 JSON 数组：[{"kind":"preference|routine|decision_style|relation|goal|fact","key":"","value":"","confidence":0.0,"evidence":""}]，没有就输出 []。',
      '证据：',
      ev.slice(0, 10_000),
    ].join('\n');
    let raw: string;
    try {
      raw = await this.deps.complete(prompt, signal, scope);
    } catch {
      return [];
    }
    const list = extractJson(raw);
    if (!Array.isArray(list)) return [];
    const out: UserTrait[] = [];
    const now = (this.deps.now ?? (() => new Date()))().toISOString();
    for (const item of list.slice(0, 12)) {
      const o = item as Record<string, unknown>;
      const kind = o['kind'] as TraitKind;
      const key = typeof o['key'] === 'string' ? o['key'].trim().slice(0, 30) : '';
      const value = typeof o['value'] === 'string' ? o['value'].trim().slice(0, 200) : '';
      const confidence = Math.max(0, Math.min(1, Number(o['confidence']) || 0));
      if (!KINDS.includes(kind) || !key || !value || confidence < 0.4) continue;
      const prior = store.traits.find(scope, kind, key);
      if (prior?.status === 'rejected' || prior?.status === 'confirmed') continue;
      const t = store.traits.upsert(scope, {
        kind,
        key,
        value,
        confidence,
        evidence: [{ type: 'behavior', note: typeof o['evidence'] === 'string' ? o['evidence'].slice(0, 200) : undefined, at: now }],
      });
      out.push(t);
      if (t.confidence >= (this.deps.askThreshold ?? 0.8) && !prior) {
        store.pending.create({
          householdId: scope.householdId,
          memberId: scope.memberId,
          engineId: null,
          tool: 'user_model_confirm',
          args: { id: t.id, confirm: true },
          preview: `我注意到：${key}——${value}。要记下来吗？`,
          reason: typeof o['evidence'] === 'string' ? o['evidence'].slice(0, 200) : '从你最近的选择推断',
        });
      }
    }
    return out;
  }
}
