/*
 * 模型兜底抽取（docs/PRODUCT_BACKLOG.md 3B.1）：规则认不出的文字，交给模型抽取成结构化事务。
 * 只在规则失败后调用；模型不可用或输出不合格时保持规则的结果（待办），绝不因此丢信息。
 */
import { parseUserTime } from '@hearth/core';
import type { Matter, Scope, Store } from '@hearth/store';

/** 调用模型：给出提示，返回模型的原始文本。由启动时注入（经 Hearth 模型网关）。 */
export type Complete = (prompt: string, signal: AbortSignal, scope: Scope) => Promise<string>;

export interface SmartFields {
  kind: 'todo' | 'bill' | 'appointment' | 'trip' | 'event' | 'info';
  title: string;
  dueAt: string | null;
  amount: number | null;
  who: string | null;
  place: string | null;
  note: string | null;
}

const KINDS = new Set<SmartFields['kind']>([
  'todo',
  'bill',
  'appointment',
  'trip',
  'event',
  'info',
]);

export function buildExtractPrompt(text: string, nowLocal: string): string {
  return [
    '[hearth:private]',
    '你是家庭事务助理。从下面这段文字里抽取“一件要处理的事”，只输出一个 JSON 对象，不要任何解释。',
    '字段：',
    '- kind：todo（待办）| bill（要付的钱）| appointment（预约、看病、办事）| trip（出行）| event（活动、聚会、家长会）| info（只是信息，无需处理）',
    '- title：12 个字以内，动词开头，例如“交研学费”“带孩子打疫苗”',
    '- dueAt：截止或发生时间，本地时间 “YYYY-MM-DD HH:mm”；只有日期时用 09:00；没有时间写 null',
    '- amount：金额（元，数字），没有写 null',
    '- who：涉及的家人（如“儿子”“老婆”），没有写 null',
    '- place：地点，没有写 null',
    '- note：一句话补充（如需要带的东西），没有写 null',
    `现在是 ${nowLocal}。“明天”“下周五”按这个时间换算。`,
    '文字：',
    '"""',
    text.slice(0, 3000),
    '"""',
  ].join('\n');
}

/** 解析模型输出：容忍 ```json 包裹和前后多余文字；不合格返回 undefined。 */
export function parseSmartFields(raw: string, timezone: string): SmartFields | undefined {
  const start = raw.indexOf('{');
  const end = raw.lastIndexOf('}');
  if (start < 0 || end <= start) return undefined;
  let obj: Record<string, unknown>;
  try {
    obj = JSON.parse(raw.slice(start, end + 1)) as Record<string, unknown>;
  } catch {
    return undefined;
  }
  const kind = obj['kind'];
  const title = typeof obj['title'] === 'string' ? obj['title'].trim() : '';
  if (typeof kind !== 'string' || !KINDS.has(kind as SmartFields['kind']) || !title)
    return undefined;
  const str = (k: string) => {
    const v = obj[k];
    return typeof v === 'string' && v.trim() && v.trim() !== 'null' ? v.trim().slice(0, 200) : null;
  };
  let dueAt: string | null = null;
  const due = str('dueAt');
  if (due) {
    try {
      dueAt = parseUserTime(due, timezone).toISOString();
    } catch {
      dueAt = null;
    }
  }
  const amt = obj['amount'];
  const amount =
    typeof amt === 'number' && Number.isFinite(amt) && amt > 0
      ? Math.round(amt * 100) / 100
      : typeof amt === 'string' && /^\d+(\.\d+)?$/.test(amt)
        ? Number(amt)
        : null;
  return {
    kind: kind as SmartFields['kind'],
    title: title.slice(0, 40),
    dueAt,
    amount,
    who: str('who'),
    place: str('place'),
    note: str('note'),
  };
}

/**
 * 把规则生成的“待办”细化成结构化事务：标题、期限、类型、金额。
 * 结果写回同一条事务（保留原文），并记一条管家日志。
 */
export class SmartExtractor {
  constructor(
    private readonly deps: {
      store: Store;
      complete: Complete;
      timezone: string;
      nowLocal: () => string;
      /** 事务变化后（主动引擎据此重新规划推送） */
      onMatter?: (scope: Scope, matter: Matter) => void;
      timeoutMs?: number;
    },
  ) {}

  async refine(scope: Scope, matterId: string): Promise<Matter | undefined> {
    const { store } = this.deps;
    const matter = store.matters.get(scope, matterId);
    // 只细化随手交代生成的待办；没有合并键的无法回写到同一条事务
    if (!matter || matter.kind !== 'todo' || matter.status !== 'open' || !matter.dedupeKey)
      return undefined;
    const text = typeof matter.fields['text'] === 'string' ? matter.fields['text'] : matter.title;

    let raw: string;
    try {
      raw = await this.deps.complete(
        buildExtractPrompt(text, this.deps.nowLocal()),
        AbortSignal.timeout(this.deps.timeoutMs ?? 60_000),
        scope,
      );
    } catch {
      return undefined; // 模型不可用：保持待办
    }
    const f = parseSmartFields(raw, this.deps.timezone);
    if (!f) return undefined;

    const kind = f.kind === 'info' ? 'todo' : f.kind;
    const detail =
      [
        f.amount !== null
          ? `¥${f.amount.toLocaleString('zh-CN', { minimumFractionDigits: 2 })}`
          : '',
        f.who ?? '',
        f.place ?? '',
        f.note ?? '',
      ]
        .filter(Boolean)
        .join(' · ') || matter.detail;
    const { matter: next, changed } = store.matters.upsert(scope, {
      kind: matter.kind,
      title: f.title,
      detail,
      dueAt: f.dueAt,
      fields: {
        smart: { kind, amount: f.amount, who: f.who, place: f.place, note: f.note },
      },
      dedupeKey: matter.dedupeKey ?? undefined,
    });
    if (changed) {
      store.journal.add(scope, {
        at: new Date(),
        kind: 'matter.refined',
        summary: `整理：${next.title}${next.dueAt ? '，已设期限' : ''}`,
        matterId: next.id,
      });
      this.deps.onMatter?.(scope, next);
    }
    return next;
  }
}
