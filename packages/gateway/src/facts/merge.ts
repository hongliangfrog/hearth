import { createHash } from 'node:crypto';
import type { FactInput, FactKind } from '@hearth/core';

/*
 * 事实合并规则（EVOLUTION_DESIGN §2.2）。全部是纯函数，便于单测。
 */

const norm = (s: string | null | undefined): string =>
  (s ?? '').toLowerCase().replace(/[\s\p{P}\p{S}]+/gu, '');

const hash = (s: string): string => createHash('sha256').update(s).digest('hex').slice(0, 16);

/** 时间取整到 10 分钟，用于钱的去重键。 */
export function roundTo10Min(iso: string): string {
  const t = Date.parse(iso);
  if (Number.isNaN(t)) return iso.slice(0, 13);
  return new Date(Math.floor(t / 600_000) * 600_000).toISOString();
}

/** 每种实体的去重键。同一键的多个来源合并为一条。 */
export function dedupeKeyOf(f: FactInput): string {
  switch (f.kind) {
    case 'money':
      return hash(`${f.direction}|${f.amountCents}|${norm(f.accountTail)}|${roundTo10Min(f.occurredAt)}`);
    case 'asset_doc':
      return hash(`${f.docType}|${norm(f.holder)}|${norm(f.numberTail)}`);
    case 'health':
      return hash(`${norm(f.person)}|${norm(f.metric)}|${(f.measuredAt ?? '').slice(0, 10)}`);
    case 'commitment':
      return hash(`${norm(f.who)}|${norm(f.toWhom)}|${norm(f.what)}|${(f.dueAt ?? '').slice(0, 10)}`);
    case 'person':
      return hash(`${norm(f.name)}`);
    case 'place':
      return hash(`${f.placeKind}|${norm(f.name)}`);
  }
}

/** 到期时间：证件 expiresAt、承诺 dueAt（统一成 ISO 日期时间；无则 null）。 */
export function dueAtOf(f: FactInput): string | null {
  const raw = f.kind === 'asset_doc' ? f.expiresAt : f.kind === 'commitment' ? f.dueAt : null;
  if (!raw) return null;
  const t = Date.parse(raw.length === 10 ? `${raw}T00:00:00+08:00` : raw);
  return Number.isNaN(t) ? null : new Date(t).toISOString();
}

export function amountCentsOf(f: FactInput): number | null {
  return f.kind === 'money' ? f.amountCents : null;
}

export function occurredAtOf(f: FactInput): string | null {
  if (f.kind === 'money') return f.occurredAt;
  if (f.kind === 'health') return f.measuredAt;
  return null;
}

/** 去掉 kind/title/confidence，其余进 attrs_json。 */
export function attrsOf(f: FactInput): Record<string, unknown> {
  const { kind: _k, title: _t, confidence: _c, attrs, ...rest } = f as FactInput & { attrs: Record<string, unknown> };
  return { ...attrs, ...rest };
}

export type SourceKind = 'rule' | 'llm' | 'vision' | 'owner';

/**
 * 置信度上限：
 * - 主人口述 1.0；规则 0.95；视觉 0.85（OCR 核对失败时调用方已降到 ≤0.5）；
 * - LLM 抽取 0.8，但“动账”只靠 LLM 的上限 0.6（涉钱必须规则或两个来源互证）。
 */
export function capConfidence(kind: FactKind, source: SourceKind, c: number): number {
  const cap =
    source === 'owner' ? 1 : source === 'rule' ? 0.95 : source === 'vision' ? 0.85 : kind === 'money' ? 0.6 : 0.8;
  return Math.max(0, Math.min(cap, c));
}

export interface MergeDecision {
  action: 'create' | 'merge' | 'conflict';
  confidence: number;
  /** 两个不同来源互证 */
  corroborated: boolean;
}

interface ExistingLite {
  confidence: number;
  amountCents: number | null;
  dueAt: string | null;
  sourceLabels: string[];
}

/**
 * 同键已有事实时的合并决策：
 * - 金额或到期日冲突（同键理论上不会，但证件/承诺的日期可能被改）→ conflict，不覆盖，交账本体检；
 * - 否则 merge：置信度取大，来源不同则互证。
 */
export function decideMerge(
  existing: ExistingLite | undefined,
  incoming: { amountCents: number | null; dueAt: string | null; confidence: number; label: string },
): MergeDecision {
  if (!existing) return { action: 'create', confidence: incoming.confidence, corroborated: false };
  const amountDiffers =
    existing.amountCents !== null && incoming.amountCents !== null && existing.amountCents !== incoming.amountCents;
  const dueDiffers =
    existing.dueAt !== null && incoming.dueAt !== null && existing.dueAt.slice(0, 10) !== incoming.dueAt.slice(0, 10);
  if (amountDiffers || dueDiffers) {
    return { action: 'conflict', confidence: incoming.confidence, corroborated: false };
  }
  const corroborated = !existing.sourceLabels.includes(incoming.label);
  return {
    action: 'merge',
    confidence: Math.max(existing.confidence, incoming.confidence),
    corroborated,
  };
}

/** 涉钱事实是否只靠 LLM（需要标“待确认”）。 */
export function moneyNeedsConfirm(kind: FactKind, source: SourceKind, corroborated: boolean): boolean {
  return kind === 'money' && source === 'llm' && !corroborated;
}

/** “完整”判定：用于完整度圆环。 */
export function isComplete(kind: FactKind, attrs: Record<string, unknown>, dueAt: string | null): boolean {
  switch (kind) {
    case 'asset_doc':
      return dueAt !== null;
    case 'money':
      return attrs['amountCents'] !== undefined || attrs['occurredAt'] !== undefined;
    case 'commitment':
      return dueAt !== null && Boolean(attrs['what']);
    case 'health':
      return Boolean(attrs['metric']) && attrs['value'] !== null && attrs['value'] !== undefined;
    case 'person':
      return Boolean(attrs['relation']);
    case 'place':
      return true;
  }
}
