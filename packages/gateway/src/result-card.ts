import { sanitizeText } from '@hearth/core';
import type { ActionCard } from '@hearth/engine';

/*
 * Result_Card（需求 11.3、11.4）：一轮对话结束后，给主人一张"结果卡"，分三块：
 *   done     已办 —— 管家这一轮真的做成的事，每一项都带"撤销"；
 *   decide   等你决定 —— 待确认的操作 / 要你拍板的问题，带选项按钮；
 *   next     下一步 —— 接下来会发生什么（下次提醒、等回音到哪天）。
 *
 * 可信度（Property 3）：卡里每个"已办项"都必须和审计核对——这一轮里确实有一条 decision=ok 的
 * 工具审计记录与之对应。对不上的（模型说做了但没做、或者工具失败了）一律剔除，并记入 issues，
 * 这样界面上永远不会出现"声称已办但没办"的项。
 *
 * 生成在两个地方：
 *   - dsh 引擎：由插件在收尾时调用 turn_summary 给出 items；
 *   - butler（native）：由本文件的 composeResultCard 根据本轮 tool_result 合成。
 * 两者最终都走 reconcile()，过同一道核对。
 */

export interface DoneItem {
  kind: ActionCard['kind'];
  title: string;
  subtitle?: string;
  /** 管家日志 ID；有则可撤销 */
  undo?: string;
  /** 对应的工具与调用 ID（核对用） */
  tool?: string;
  callId?: string;
}

export interface DecideItem {
  title: string;
  subtitle?: string;
  pendingId?: string;
  /** 决定题（matter_decide / decision_memo）的选项，可直接在通知上点选 */
  options?: string[];
  matterId?: string;
}

export interface NextItem {
  text: string;
  at?: string;
}

export interface ResultCard {
  v: 1;
  done: DoneItem[];
  decide: DecideItem[];
  next: NextItem[];
  /** 没能做成的事和被剔除的项，给主人如实说明 */
  issues: string[];
}

export interface TurnToolCall {
  callId: string;
  tool: string;
  ok: boolean;
  card?: ActionCard;
  summary?: string;
}

/** 审计里本轮的工具执行记录（action = tool.<name>，decision = ok | error | …）。 */
export interface AuditedCall {
  tool: string;
  decision: string;
}

/**
 * 根据本轮工具结果合成结果卡（butler 路径）。
 * 只看带 card 的结果：pending → 等你决定；其余 → 已办；失败的 → issues。
 */
export function composeResultCard(calls: readonly TurnToolCall[]): ResultCard {
  const card: ResultCard = { v: 1, done: [], decide: [], next: [], issues: [] };
  for (const c of calls) {
    if (!c.ok) {
      card.issues.push(`${friendlyTool(c.tool)}没有成功${c.summary ? `：${c.summary.slice(0, 60)}` : ''}`);
      continue;
    }
    const a = c.card;
    if (!a) continue;
    if (a.kind === 'pending') {
      card.decide.push({ title: a.title, subtitle: a.subtitle, pendingId: a.pendingId });
      continue;
    }
    if (a.kind === 'decision') {
      card.decide.push({ title: a.title, subtitle: a.subtitle });
      continue;
    }
    card.done.push({
      kind: a.kind,
      title: a.title,
      subtitle: a.subtitle,
      undo: a.undo,
      tool: c.tool,
      callId: c.callId,
    });
    if (a.kind === 'reminder' && a.subtitle) card.next.push({ text: `${a.subtitle} 会提醒你：${a.title}` });
  }
  return sanitizeResultCard(card);
}

/**
 * 结果卡里给人看的字段统一过净化（R06 M2）；
 * undo / pendingId / tool / callId 这些接线用的 ID 保留不动。
 */
function sanitizeResultCard(card: ResultCard): ResultCard {
  return {
    ...card,
    done: card.done.map((d) => ({
      ...d,
      title: sanitizeText(d.title),
      subtitle: d.subtitle === undefined ? d.subtitle : sanitizeText(d.subtitle),
    })),
    decide: card.decide.map((d) => ({
      ...d,
      title: sanitizeText(d.title),
      subtitle: d.subtitle === undefined ? d.subtitle : sanitizeText(d.subtitle),
    })),
    next: card.next.map((n) => ({ ...n, text: sanitizeText(n.text) })),
    issues: card.issues.map(sanitizeText),
  };
}

/**
 * 核对（Property 3）：已办项必须在审计里有对应的成功记录；对不上的剔除并记入 issues。
 * 没有 tool 字段的项（例如引擎给的概括）不能证明，一律剔除。
 * audited 是本轮内的审计调用列表；同一工具多次调用时，按个数匹配（不会一条审计证明两项）。
 */
export function reconcile(card: ResultCard, audited: readonly AuditedCall[]): ResultCard {
  const okCount = new Map<string, number>();
  for (const a of audited) if (a.decision === 'ok') okCount.set(a.tool, (okCount.get(a.tool) ?? 0) + 1);

  const done: DoneItem[] = [];
  const issues = [...card.issues];
  for (const item of card.done) {
    const left = item.tool ? (okCount.get(item.tool) ?? 0) : 0;
    if (item.tool && left > 0) {
      okCount.set(item.tool, left - 1);
      done.push(item);
    } else {
      issues.push(`「${item.title}」没有在审计里找到对应的执行记录，已不计入已办`);
    }
  }
  return { ...card, done, issues: dedupe(issues) };
}

const dedupe = (xs: string[]): string[] => [...new Set(xs)];

/** 卡片是不是空的（没必要展示）。 */
export function isEmptyCard(c: ResultCard): boolean {
  return c.done.length === 0 && c.decide.length === 0 && c.next.length === 0 && c.issues.length === 0;
}

const TOOL_NAME: Record<string, string> = {
  reminder_create: '建提醒',
  reminder_update: '改提醒',
  reminder_delete: '删提醒',
  memory_save: '记住这件事',
  matter_create: '交给管家跟进',
  matter_update: '更新事务',
  matter_step: '推进事务',
  family_remind: '提醒家人',
};

export function friendlyTool(name: string): string {
  return TOOL_NAME[name] ?? name;
}

/** 给"等你决定"通知按钮用：最多 3 个选项，文案截短。 */
export function notificationActions(item: DecideItem): string[] {
  if (item.options?.length) return item.options.slice(0, 3).map((o) => o.slice(0, 12));
  if (item.pendingId) return ['确认', '不用'];
  return [];
}
