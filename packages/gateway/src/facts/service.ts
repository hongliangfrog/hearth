import { FACT_DOMAINS, factInputSchema } from '@hearth/core';
import type { FactKind, Logger } from '@hearth/core';
import type { Fact, FactSource, Scope, Store } from '@hearth/store';
import {
  amountCentsOf,
  attrsOf,
  capConfidence,
  decideMerge,
  dedupeKeyOf,
  dueAtOf,
  isComplete,
  moneyNeedsConfirm,
  occurredAtOf,
} from './merge.js';
import type { SourceKind } from './merge.js';

/*
 * 事实层服务（EVOLUTION_DESIGN §4.4）：upsert / query / completeness / audit。
 * 涉钱：只靠 LLM 的动账置信度 ≤ 0.6 并标“待确认”；规则或两个来源互证才算数。
 */
export interface FactWithSources extends Fact {
  sources: FactSource[];
  needsConfirm: boolean;
}

export interface UpsertResult {
  fact: Fact;
  created: boolean;
  conflict: boolean;
}

export interface AuditIssue {
  kind: 'missing' | 'stale' | 'conflict';
  factId: string;
  text: string;
}

export class FactService {
  constructor(
    private readonly store: Store,
    private readonly logger: Logger,
    private readonly now: () => Date = () => new Date(),
    /** 到期联动：事实写入后为证件/承诺生成事务（由 bootstrap 注入，可空） */
    private readonly onDue?: (scope: Scope, fact: Fact) => void,
  ) {}

  /** 入账一条事实。input 先过 zod；source/label 记录出处。 */
  upsert(
    scope: Scope,
    raw: unknown,
    src: { source: SourceKind; lifeEventId?: string | null; label: string; field?: string | null },
  ): UpsertResult | undefined {
    const parsed = factInputSchema.safeParse(raw);
    if (!parsed.success) {
      this.logger.warn({ issues: parsed.error.issues.length }, '事实未通过校验，已丢弃');
      return undefined;
    }
    const f = parsed.data;
    const key = dedupeKeyOf(f);
    const dueAt = dueAtOf(f);
    const amountCents = amountCentsOf(f);
    const existing = this.store.facts.findActive(scope, f.kind, key);
    const decision = decideMerge(
      existing
        ? {
            confidence: existing.confidence,
            amountCents: existing.amountCents,
            dueAt: existing.dueAt,
            sourceLabels: this.store.facts.sources(existing.id).map((s) => s.label ?? ''),
          }
        : undefined,
      {
        amountCents,
        dueAt,
        confidence: capConfidence(f.kind, src.source, f.confidence),
        label: src.label,
      },
    );
    const attrs = attrsOf(f);
    const verifiedAt =
      src.source === 'owner' || decision.corroborated ? this.now().toISOString() : (existing?.verifiedAt ?? null);

    if (decision.action === 'create') {
      const fact = this.store.facts.insert(scope, {
        kind: f.kind,
        title: f.title,
        attrs: { ...attrs, source: src.source },
        confidence: decision.confidence,
        dedupeKey: key,
        dueAt,
        amountCents,
        occurredAt: occurredAtOf(f),
        verifiedAt: src.source === 'owner' ? verifiedAt : null,
      });
      this.store.facts.addSource(fact.id, { lifeEventId: src.lifeEventId, field: src.field, label: src.label });
      this.safeDue(scope, fact);
      return { fact, created: true, conflict: false };
    }
    if (decision.action === 'conflict' && existing) {
      // 不覆盖：新建一条已归档的冲突记录，交账本体检
      const conflictFact = this.store.facts.insert(scope, {
        kind: f.kind,
        title: f.title,
        attrs: { ...attrs, source: src.source, conflictWith: existing.id },
        confidence: Math.min(decision.confidence, 0.5),
        dedupeKey: `${key}:conflict:${this.now().getTime()}`,
        dueAt,
        amountCents,
        occurredAt: occurredAtOf(f),
        status: 'archived',
      });
      this.store.facts.addSource(conflictFact.id, { lifeEventId: src.lifeEventId, field: src.field, label: src.label });
      return { fact: existing, created: false, conflict: true };
    }
    // decideMerge 保证 merge 时基准存在；防御式收口：拿不到就当新建，不带着 undefined 往下走
    if (!existing) throw new Error('事实合并缺基准记录：' + key);
    const merged = this.store.facts.update(scope, existing.id, {
      confidence: decision.confidence,
      verifiedAt,
      attrs: { ...existing.attrs, ...attrs },
      dueAt: dueAt ?? existing.dueAt,
    });
    if (decision.corroborated) {
      this.store.facts.addSource(existing.id, { lifeEventId: src.lifeEventId, field: src.field, label: src.label });
    }
    return { fact: merged ?? existing, created: false, conflict: false };
  }

  private safeDue(scope: Scope, fact: Fact): void {
    if (!fact.dueAt) return;
    try {
      this.onDue?.(scope, fact);
    } catch (err) {
      this.logger.warn({ err: String(err) }, '事实到期联动失败');
    }
  }

  withSources(f: Fact): FactWithSources {
    const sources = this.store.facts.sources(f.id);
    const src = f.attrs['source'];
    const corroborated = f.verifiedAt !== null;
    return {
      ...f,
      sources,
      needsConfirm: moneyNeedsConfirm(f.kind, src === 'llm' ? 'llm' : 'rule', corroborated) || f.confidence < 0.6,
    };
  }

  query(
    scope: Scope,
    q: { kind?: FactKind; q?: string; dueWithinDays?: number; limit?: number },
  ): FactWithSources[] {
    return this.store.facts.list(scope, q).map((f) => this.withSources(f));
  }

  /** 六个域的完整度（总纲 §4.1）：完整条数 / 总条数；没有任何条目时为 null。 */
  completeness(scope: Scope): Array<{
    domain: string;
    title: string;
    total: number;
    complete: number;
    ratio: number | null;
    next: { title: string; dueAt: string } | null;
  }> {
    return FACT_DOMAINS.map((d) => {
      const facts = (d.kinds as readonly FactKind[]).flatMap((k) => this.store.facts.list(scope, { kind: k, limit: 200 }));
      const complete = facts.filter((f) => isComplete(f.kind, f.attrs, f.dueAt)).length;
      const upcoming = facts
        .filter((f): f is Fact & { dueAt: string } => f.dueAt !== null && Date.parse(f.dueAt) >= this.now().getTime())
        .sort((a, b) => Date.parse(a.dueAt) - Date.parse(b.dueAt))[0];
      return {
        domain: d.id,
        title: d.title,
        total: facts.length,
        complete,
        ratio: facts.length === 0 ? null : complete / facts.length,
        next: upcoming ? { title: upcoming.title, dueAt: upcoming.dueAt } : null,
      };
    });
  }

  /** 账本体检：缺失、过期、冲突，最多 3 条。 */
  audit(scope: Scope): AuditIssue[] {
    const issues: AuditIssue[] = [];
    const nowMs = this.now().getTime();
    const active = this.store.facts.list(scope, { limit: 200 });
    for (const f of active) {
      if (f.kind === 'asset_doc' && f.dueAt === null) {
        issues.push({ kind: 'missing', factId: f.id, text: `「${f.title}」还没有有效期` });
      } else if (f.dueAt !== null && Date.parse(f.dueAt) < nowMs && f.kind === 'asset_doc') {
        issues.push({ kind: 'stale', factId: f.id, text: `「${f.title}」已过期，要续办吗` });
      }
    }
    for (const f of this.store.facts.list(scope, { status: 'archived', limit: 50 })) {
      if (typeof f.attrs['conflictWith'] === 'string') {
        issues.push({ kind: 'conflict', factId: f.id, text: `「${f.title}」两个来源的数字对不上，请核对` });
      }
    }
    return issues.slice(0, 3);
  }

  /** 把规则抽取结果（动账/账单/行程…）写入事实层。 */
  fromRule(
    scope: Scope,
    ex: { kind: string; fields: Record<string, unknown> },
    meta: { lifeEventId: string; label: string; receivedAt: string },
  ): void {
    const f = ex.fields;
    if (ex.kind === 'payment' && typeof f['amount'] === 'number') {
      this.upsert(
        scope,
        {
          kind: 'money',
          title: `${f['direction'] === 'in' ? '收入' : '支出'} ¥${f['amount']}${f['merchant'] ? ` · ${String(f['merchant'])}` : ''}`,
          confidence: 0.95,
          moneyKind: 'payment',
          direction: f['direction'] === 'in' ? 'in' : 'out',
          amountCents: Math.round((f['amount'] as number) * 100),
          counterparty: typeof f['merchant'] === 'string' ? f['merchant'] : null,
          accountTail: typeof f['cardTail'] === 'string' ? f['cardTail'] : null,
          occurredAt: meta.receivedAt,
        },
        { source: 'rule', lifeEventId: meta.lifeEventId, label: meta.label },
      );
    } else if (ex.kind === 'bill' && typeof f['amount'] === 'number') {
      this.upsert(
        scope,
        {
          kind: 'money',
          title: `${typeof f['issuer'] === 'string' ? f['issuer'] : '账单'} ¥${f['amount']}`,
          confidence: 0.9,
          moneyKind: 'bill',
          direction: 'out',
          amountCents: Math.round((f['amount'] as number) * 100),
          counterparty: typeof f['issuer'] === 'string' ? f['issuer'] : null,
          accountTail: typeof f['cardTail'] === 'string' ? f['cardTail'] : null,
          occurredAt:
            typeof f['dueDate'] === 'string' && !Number.isNaN(Date.parse(`${f['dueDate']}T00:00:00+08:00`))
              ? new Date(`${f['dueDate']}T00:00:00+08:00`).toISOString()
              : meta.receivedAt,
          attrs: { dueDate: f['dueDate'] ?? null },
        },
        { source: 'rule', lifeEventId: meta.lifeEventId, label: meta.label },
      );
    }
  }
}
