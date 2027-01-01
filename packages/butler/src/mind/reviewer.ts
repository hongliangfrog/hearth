/*
 * 复盘与下一步（需求 29）。
 * 先用确定性统计算出数字，再交给思考档模型写成人话；模型只能引用统计结果与记录 ID。
 * 写完核对数字：文中出现的金额 / 件数必须来自统计，不一致时退回模板版本（不编数字）。
 * 没有新内容的周期不生成、不推送。
 */
import { formatLocal, localDayRange } from '@hearth/core';
import type { InsightAction, InsightEvidence, Matter, Review, ReviewKind, Scope, Store } from '@hearth/store';
import type { Complete } from '../smart-extract.js';
import { extractJson } from './json.js';

const DAY = 86_400_000;
const yuan = (n: number) => `¥${n.toLocaleString('zh-CN', { maximumFractionDigits: 2 })}`;

export interface Stats {
  period: string;
  from: string;
  to: string;
  done: Array<{ id: string; title: string }>;
  open: Array<{ id: string; title: string; deadline: string | null }>;
  decide: Array<{ id: string; title: string }>;
  spentOut: number;
  spentIn: number;
  topCategories: Array<{ category: string; amount: number }>;
  autoActions: number;
  insightsOpen: Array<{ id: string; title: string }>;
  tomorrow: string[];
}

export interface ReviewerDeps {
  store: Store;
  timezone: string;
  complete?: Complete;
  deliver?: (scope: Scope, review: Review) => void;
  now?: () => Date;
}

export class Reviewer {
  constructor(private readonly deps: ReviewerDeps) {}

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 周期统计（纯数据，可测）。 */
  stats(scope: Scope, kind: Exclude<ReviewKind, 'matter'>, at: Date = this.now()): Stats {
    const { store, timezone } = this.deps;
    const day = localDayRange(at, timezone);
    const span = kind === 'daily' ? 1 : kind === 'weekly' ? 7 : 30;
    const from = new Date(day.end.getTime() - span * DAY);
    const to = day.end;
    const period =
      kind === 'daily'
        ? formatLocal(at, timezone).slice(0, 10)
        : kind === 'weekly'
          ? `${formatLocal(from, timezone).slice(0, 10)}~${formatLocal(new Date(to.getTime() - 1), timezone).slice(0, 10)}`
          : formatLocal(at, timezone).slice(0, 7);
    const all = store.matters.updatedSince(scope, from.toISOString(), 500);
    const done = all.filter((m) => m.status === 'done' && m.closedAt && m.closedAt >= from.toISOString());
    const open = store.matters.list(scope, { status: 'open', limit: 200 });
    const txns = store.finance.list(scope, from, to, 5000);
    const byCat = new Map<string, number>();
    let out = 0;
    let inc = 0;
    for (const t of txns) {
      if (t.direction === 'out') {
        out += t.amount;
        byCat.set(t.category, (byCat.get(t.category) ?? 0) + t.amount);
      } else inc += t.amount;
    }
    const counts = store.journal.counts(scope, from, to);
    const autoActions = Object.values(counts).reduce((a, b) => a + (b ?? 0), 0);
    const tomorrowRange = { from: day.end, to: new Date(day.end.getTime() + DAY) };
    const tomorrow = store.calendar
      .list(scope, tomorrowRange.from, tomorrowRange.to)
      .map((e) => `${e.allDay ? '全天' : formatLocal(new Date(e.startAt), timezone).slice(11, 16)} ${e.title}`);
    return {
      period,
      from: from.toISOString(),
      to: to.toISOString(),
      done: done.map((m) => ({ id: m.id, title: m.title })),
      open: open
        .filter((m) => m.phase !== 'decide')
        .slice(0, 20)
        .map((m) => ({ id: m.id, title: m.title, deadline: m.deadlineAt ?? m.dueAt })),
      decide: open.filter((m) => m.phase === 'decide').map((m) => ({ id: m.id, title: m.title })),
      spentOut: round2(out),
      spentIn: round2(inc),
      topCategories: [...byCat.entries()]
        .sort((a, b) => b[1] - a[1])
        .slice(0, 5)
        .map(([category, amount]) => ({ category, amount: round2(amount) })),
      autoActions,
      insightsOpen: store.insights.list(scope, { limit: 5 }).map((i) => ({ id: i.id, title: i.title })),
      tomorrow,
    };
  }

  /** 周期复盘：已存在或没有新内容时返回 undefined。 */
  async periodic(scope: Scope, kind: Exclude<ReviewKind, 'matter'>, signal: AbortSignal): Promise<Review | undefined> {
    const s = this.stats(scope, kind);
    if (this.deps.store.reviews.exists(scope, kind, s.period)) return undefined;
    const empty = s.done.length === 0 && s.decide.length === 0 && s.spentOut === 0 && s.open.length === 0 && s.tomorrow.length === 0;
    if (empty) return undefined;
    const fallback = templateReview(kind, s);
    const written = await this.write(scope, periodicPrompt(kind, s), s, signal);
    const review = this.deps.store.reviews.create(scope, {
      kind,
      period: s.period,
      title: fallback.title,
      body: written?.body ?? fallback.body,
      actions: written?.actions ?? fallback.actions,
      evidence: [...s.done, ...s.decide].slice(0, 20).map((m) => ({ ref: m.id, text: m.title })),
    });
    if (review) this.deps.deliver?.(scope, review);
    return review;
  }

  /** 事务结案复盘：时间线、用时花费、顺与不顺、一条经验、下次安排。 */
  async matter(scope: Scope, m: Matter, signal: AbortSignal): Promise<Review | undefined> {
    if (m.status !== 'done') return undefined;
    const { store, timezone } = this.deps;
    if (store.reviews.exists(scope, 'matter', m.id)) return undefined;
    const events = store.matters.events(scope, m.id, 50);
    // 只有真正“办过”的事才复盘：至少 3 次推进，或花了钱
    const amount = typeof (m.fields['smart'] as { amount?: unknown } | undefined)?.amount === 'number'
      ? ((m.fields['smart'] as { amount: number }).amount)
      : null;
    if (events.length < 3 && amount === null) return undefined;
    const days = Math.max(1, Math.round((Date.parse(m.closedAt ?? m.updatedAt) - Date.parse(m.createdAt)) / DAY));
    const timeline = events.map((e) => `${formatLocal(new Date(e.createdAt), timezone).slice(5, 16)} ${e.summary}`);
    const facts = { title: m.title, days, amount, steps: events.length, timeline };
    const fallbackBody = [
      `用时 ${days} 天，推进 ${events.length} 次${amount !== null ? `，花费 ${yuan(amount)}` : ''}。`,
      ...timeline.slice(-6).map((t) => `· ${t}`),
    ].join('\n');
    const prompt = [
      '[hearth:private]',
      '你是这个家的管家。一件事刚办完，请写一份简短复盘（中文，先结论）：',
      '1）一句话结果；2）顺利的、不顺的地方（各最多 2 条，具体到哪一步）；3）一条下次能复用的经验（做事规矩或剧本修改）；4）下次发生时的安排（如每年一次就写明年的触发时间）。',
      '只能使用下面给出的数字与事实，不要编造。输出 JSON：{"body":"复盘正文","lesson":"一条经验","next":[{"label":"按钮文字","delegate":"交给管家时的原话"}]}',
      JSON.stringify(facts),
    ].join('\n');
    const written = await this.write(scope, prompt, { allowed: [days, amount ?? 0, events.length] }, signal);
    const actions: InsightAction[] = written?.actions ?? [];
    if (written?.lesson) {
      actions.unshift({ label: '记成做事规矩', delegate: `把这条经验记成做事规矩：${written.lesson}` });
    }
    const review = store.reviews.create(scope, {
      kind: 'matter',
      period: m.id,
      title: `复盘：${m.title}`,
      body: written?.body ? `${written.body}${written.lesson ? `\n经验：${written.lesson}` : ''}` : fallbackBody,
      actions: actions.slice(0, 5),
      evidence: [{ ref: m.id, text: m.title }],
    });
    if (review) this.deps.deliver?.(scope, review);
    return review;
  }

  /** 交给模型写；数字核对不过返回 undefined（调用方用模板版）。 */
  private async write(
    scope: Scope,
    prompt: string,
    s: Stats | { allowed: number[] },
    signal: AbortSignal,
  ): Promise<{ body: string; lesson?: string; actions: InsightAction[] } | undefined> {
    if (!this.deps.complete) return undefined;
    let raw: string;
    try {
      raw = await this.deps.complete(prompt, signal, scope);
    } catch {
      return undefined;
    }
    const o = extractJson(raw) as { body?: unknown; lesson?: unknown; next?: unknown } | undefined;
    const body = typeof o?.body === 'string' ? o.body.trim().slice(0, 2000) : '';
    if (!body) return undefined;
    if (!numbersBacked(body, 'allowed' in s ? s.allowed : allowedNumbers(s))) return undefined;
    const actions = (Array.isArray(o?.next) ? o.next : [])
      .map((a) => {
        const r = a as Record<string, unknown>;
        return typeof r?.['label'] === 'string' && typeof r['delegate'] === 'string'
          ? { label: r['label'].slice(0, 20), delegate: r['delegate'].slice(0, 200) }
          : undefined;
      })
      .filter((a): a is { label: string; delegate: string } => a !== undefined)
      .slice(0, 5);
    return { body, lesson: typeof o?.lesson === 'string' ? o.lesson.slice(0, 200) : undefined, actions };
  }
}

function round2(n: number): number {
  return Math.round(n * 100) / 100;
}

/** 统计里出现过的所有数字（金额、件数）。 */
function allowedNumbers(s: Stats): number[] {
  return [
    s.spentOut,
    s.spentIn,
    s.done.length,
    s.open.length,
    s.decide.length,
    s.autoActions,
    s.tomorrow.length,
    ...s.topCategories.map((c) => c.amount),
  ];
}

/**
 * 文中出现的“金额”与“N 件/项/次”必须能在允许的数字里找到（容差 1 元 / 0）。导出供测试。
 * 日期、时间、百分比不检查。
 */
export function numbersBacked(body: string, allowed: number[]): boolean {
  const money = [...body.matchAll(/[¥￥]\s*([\d,]+(?:\.\d+)?)/g)].map((m) => Number((m[1] ?? '').replace(/,/g, '')));
  const counts = [...body.matchAll(/(\d+)\s*(件|项|次|笔|个)/g)].map((m) => Number(m[1]));
  const ok = (n: number, tol: number) => allowed.some((a) => Math.abs(a - n) <= tol);
  return money.every((n) => ok(n, 1)) && counts.every((n) => ok(n, 0));
}

function periodicPrompt(kind: Exclude<ReviewKind, 'matter'>, s: Stats): string {
  const what =
    kind === 'daily'
      ? '今晚的日终小结：今天办完了什么、还欠什么、明天要主人决定什么、明天的安排。'
      : kind === 'weekly'
        ? '本周复盘：办完了哪些事、钱花在哪（与平时比）、还卡着什么、下周最该做的 3 件事。'
        : '本月复盘：收支与主要类别、办完的大事、还开着的事、下个月要注意的（续费、到期、家人事项）。';
  return [
    '[hearth:private]',
    `你是这个家的管家。请写${what}`,
    '要求：先给一句话结论；具体、有依据，引用事务标题；不说空话；不超过 8 行。',
    '只能使用下面统计里的数字（金额、件数），不要自己计算新的数字或编造。',
    '最后给不超过 5 条下一步建议，每条都可以一键交给管家办。',
    '输出 JSON：{"body":"正文","next":[{"label":"按钮文字（≤8字）","delegate":"交给管家时的原话"}]}',
    '统计：',
    JSON.stringify(s),
  ].join('\n');
}

/** 模型不可用时的模板版。导出供测试。 */
export function templateReview(kind: Exclude<ReviewKind, 'matter'>, s: Stats): { title: string; body: string; actions: InsightAction[] } {
  const title =
    kind === 'daily' ? `今日小结 · ${s.period.slice(5)}` : kind === 'weekly' ? `本周复盘 · ${s.period}` : `本月复盘 · ${s.period}`;
  const lines: string[] = [];
  lines.push(
    `办完 ${s.done.length} 件${s.decide.length ? `，${s.decide.length} 件等你决定` : ''}${s.spentOut ? `，支出 ${yuan(s.spentOut)}` : ''}。`,
  );
  if (s.done.length) lines.push(`已办完：${s.done.slice(0, 6).map((m) => m.title).join('、')}`);
  if (s.decide.length) lines.push(`等你决定：${s.decide.slice(0, 4).map((m) => m.title).join('、')}`);
  if (s.topCategories.length && kind !== 'daily')
    lines.push(`花得最多：${s.topCategories.slice(0, 3).map((c) => `${c.category} ${yuan(c.amount)}`).join('，')}`);
  if (kind === 'daily' && s.tomorrow.length) lines.push(`明天：${s.tomorrow.slice(0, 5).join('；')}`);
  const actions: InsightAction[] = [];
  if (s.decide[0]) actions.push({ label: '去决定', delegate: `我们来把「${s.decide[0].title}」定下来` });
  const soon = s.open.find((m) => m.deadline);
  if (soon) actions.push({ label: '推进一件', delegate: `帮我推进「${soon.title}」` });
  return { title, body: lines.join('\n'), actions };
}

export type { InsightEvidence };
