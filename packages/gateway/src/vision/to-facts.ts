import type { VisionExtract } from '@hearth/core';
import type { Scope } from '@hearth/store';
import type { FactService } from '../facts/service.js';

const str = (v: unknown): string | null => (typeof v === 'string' && v.trim() ? v.trim() : null);
const num = (v: unknown): number | null => (typeof v === 'number' && Number.isFinite(v) ? v : null);
const isoDay = (d: string | null): string | null => {
  if (!d) return null;
  const t = Date.parse(`${d}T00:00:00+08:00`);
  return Number.isNaN(t) ? null : new Date(t).toISOString();
};

/**
 * 看图结果 → 事实层（EVOLUTION_DESIGN §4.3“事实落地”）。
 * 需要主人核对的（OCR 对不上）置信度已被降到 ≤0.5，事实层会据此标“待确认”。
 * 返回写入的条数。证件只存尾号；聊天里的约定落成承诺；行程交日历（此处不处理）。
 */
export function factsFromVision(facts: FactService, scope: Scope, ex: VisionExtract, label: string): number {
  const f = ex.fields;
  const base = { source: 'vision' as const, label, field: ex.type };
  let n = 0;
  const put = (raw: unknown) => {
    if (facts.upsert(scope, raw, base)) n++;
  };
  const now = new Date().toISOString();

  switch (ex.type) {
    case 'bill':
    case 'receipt': {
      const amount = num(f['amount']);
      if (amount === null) break;
      const who = str(f['issuer']) ?? str(f['merchant']);
      const date = isoDay(str(f['dueDate']) ?? str(f['date'])) ?? now;
      put({
        kind: 'money',
        title: `${who ?? (ex.type === 'bill' ? '账单' : '消费')} ¥${amount}`,
        confidence: ex.confidence,
        moneyKind: ex.type === 'bill' ? 'bill' : 'payment',
        direction: 'out',
        amountCents: Math.round(amount * 100),
        counterparty: who,
        category: str(f['category']),
        accountTail: str(f['accountTail']),
        occurredAt: date,
        attrs: { dueDate: str(f['dueDate']) },
      });
      break;
    }
    case 'id_doc': {
      const docType = str(f['docType']) ?? '证件';
      put({
        kind: 'asset_doc',
        title: `${str(f['holder']) ?? ''}${docType}`.trim(),
        confidence: ex.confidence,
        docType: /护照/.test(docType)
          ? 'passport'
          : /驾/.test(docType)
            ? 'driver'
            : /行驶/.test(docType)
              ? 'vehicle'
              : /身份/.test(docType)
                ? 'id_card'
                : 'other',
        holder: str(f['holder']),
        numberTail: str(f['numberTail']),
        expiresAt: str(f['expiresAt']),
      });
      break;
    }
    case 'policy': {
      put({
        kind: 'asset_doc',
        title: `${str(f['insurer']) ?? ''}保单${str(f['subject']) ? ` · ${str(f['subject'])}` : ''}`.trim(),
        confidence: ex.confidence,
        docType: 'insurance',
        holder: str(f['subject']),
        numberTail: null,
        issuedAt: str(f['startDate']),
        expiresAt: str(f['renewDate']) ?? str(f['endDate']),
        attrs: { premium: num(f['premium']) },
      });
      break;
    }
    case 'medical': {
      const person = str(f['person']) ?? '家人';
      const items = Array.isArray(f['items']) ? (f['items'] as Array<Record<string, unknown>>) : [];
      for (const it of items.slice(0, 20)) {
        const name = str(it['name']);
        if (!name) continue;
        put({
          kind: 'health',
          title: `${person} ${name} ${str(it['value']) ?? ''}${str(it['unit']) ?? ''}`.trim(),
          confidence: ex.confidence,
          person,
          healthKind: 'lab',
          metric: name,
          value: str(it['value']),
          unit: str(it['unit']),
          refRange: str(it['refRange']),
          abnormal: it['abnormal'] === true,
          measuredAt: str(f['date']),
        });
      }
      break;
    }
    case 'chat': {
      const ags = Array.isArray(f['agreements']) ? (f['agreements'] as Array<Record<string, unknown>>) : [];
      for (const a of ags.slice(0, 10)) {
        const what = str(a['what']);
        if (!what) continue;
        const when = str(a['when']);
        put({
          kind: 'commitment',
          title: what.slice(0, 60),
          confidence: Math.min(ex.confidence, 0.8),
          who: str(a['who']) ?? '对方',
          toWhom: '我',
          what,
          dueAt: when && /^\d{4}-\d{2}-\d{2}/.test(when) ? isoDay(when.slice(0, 10)) : null,
          attrs: { when, where: str(a['where']) },
        });
      }
      break;
    }
    default:
      break;
  }
  return n;
}
