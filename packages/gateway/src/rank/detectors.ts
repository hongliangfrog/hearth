import type { Fact } from '@hearth/store';

/*
 * E7 预判探测器（EVOLUTION_DESIGN §4.8）。每个探测器是纯函数：(事实, 现在) => 候选建议。
 * 结果只能走 SuggestionService.offer，探测器本身不碰 notifier（有单测断言）。
 */
export interface Candidate {
  key: string;
  origin: 'detector';
  category: string;
  title: string;
  loss: number;
  dueAt?: string | null;
  confidence: number;
  interrupt: number;
  payload: Record<string, unknown>;
}

const DAY = 86_400_000;
const cents = (f: Fact): number => f.amountCents ?? 0;
const yuan = (c: number): string => `¥${(c / 100).toLocaleString('zh-CN', { maximumFractionDigits: 0 })}`;

/** 证件、保单、合同在 90 / 30 / 7 天内到期。 */
export function docExpiry(facts: Fact[], now: Date): Candidate[] {
  const out: Candidate[] = [];
  for (const f of facts) {
    if (f.kind !== 'asset_doc' || !f.dueAt) continue;
    const days = Math.ceil((Date.parse(f.dueAt) - now.getTime()) / DAY);
    const stage = days <= 7 ? 7 : days <= 30 ? 30 : days <= 90 ? 90 : 0;
    if (days < 0 || stage === 0) continue;
    out.push({
      key: `docExpiry:${f.id}:${stage}`,
      origin: 'detector',
      category: 'asset_doc',
      title: `${f.title}还有 ${days} 天到期，提前办续办`,
      loss: 4,
      dueAt: f.dueAt,
      confidence: Math.max(0.6, f.confidence),
      interrupt: 2,
      payload: { factId: f.id, days },
    });
  }
  return out;
}

/** 某类支出本月累计 > 近 3 个月均值 × 1.4。 */
export function spendAnomaly(facts: Fact[], now: Date): Candidate[] {
  const money = facts.filter((f) => f.kind === 'money' && f.attrs['direction'] === 'out' && f.occurredAt);
  const monthKey = (iso: string) => iso.slice(0, 7);
  const cur = monthKey(now.toISOString());
  const prev = [1, 2, 3].map((k) => {
    const d = new Date(now.getFullYear(), now.getMonth() - k, 1);
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`;
  });
  const byCat = new Map<string, { cur: number; prev: number }>();
  for (const f of money) {
    const cat = String(f.attrs['category'] ?? '其他');
    if (!f.occurredAt) continue;
    const m = monthKey(f.occurredAt);
    const e = byCat.get(cat) ?? { cur: 0, prev: 0 };
    if (m === cur) e.cur += cents(f);
    else if (prev.includes(m)) e.prev += cents(f);
    byCat.set(cat, e);
  }
  const out: Candidate[] = [];
  for (const [cat, v] of byCat) {
    const avg = v.prev / 3;
    if (avg >= 20_000 && v.cur > avg * 1.4) {
      out.push({
        key: `spend:${cat}:${cur}`,
        origin: 'detector',
        category: 'money',
        title: `本月「${cat}」已花 ${yuan(v.cur)}，比近 3 个月平均多 ${Math.round((v.cur / avg - 1) * 100)}%`,
        loss: 2,
        confidence: 0.7,
        interrupt: 1,
        payload: { category: cat, current: v.cur, average: Math.round(avg) },
      });
    }
  }
  return out;
}

/** 有异常指标，且 90 天内没有同指标的复查记录。 */
export function healthFollowup(facts: Fact[], now: Date): Candidate[] {
  const health = facts.filter((f) => f.kind === 'health');
  const out: Candidate[] = [];
  for (const f of health) {
    if (f.attrs['abnormal'] !== true) continue;
    const at = Date.parse(f.occurredAt ?? f.createdAt);
    if (now.getTime() - at < 60 * DAY) continue; // 刚测过不急
    const recheck = health.some(
      (g) =>
        g.id !== f.id &&
        g.attrs['metric'] === f.attrs['metric'] &&
        g.attrs['person'] === f.attrs['person'] &&
        Date.parse(g.occurredAt ?? g.createdAt) > at,
    );
    if (recheck) continue;
    out.push({
      key: `health:${f.id}`,
      origin: 'detector',
      category: 'health',
      title: `${String(f.attrs['person'] ?? '家人')}的「${String(f.attrs['metric'])}」上次偏高，建议复查`,
      loss: 4,
      confidence: 0.75,
      interrupt: 2,
      payload: { factId: f.id },
    });
  }
  return out;
}

/** 30 天内同商户同金额出现 2 次以上。 */
export function duplicatePurchase(facts: Fact[], now: Date): Candidate[] {
  const recent = facts.filter(
    (f) => f.kind === 'money' && f.occurredAt && now.getTime() - Date.parse(f.occurredAt) <= 30 * DAY,
  );
  const groups = new Map<string, Fact[]>();
  for (const f of recent) {
    const k = `${String(f.attrs['counterparty'] ?? '')}|${f.amountCents}`;
    if (!f.attrs['counterparty']) continue;
    groups.set(k, [...(groups.get(k) ?? []), f]);
  }
  const out: Candidate[] = [];
  for (const [k, list] of groups) {
    if (list.length < 2) continue;
    const first = list[0];
    if (!first) continue;
    out.push({
      key: `dup:${k}`,
      origin: 'detector',
      category: 'money',
      title: `「${String(first.attrs['counterparty'])}」30 天内扣了 ${list.length} 次 ${yuan(cents(first))}，是不是重复了`,
      loss: 3,
      confidence: 0.65,
      interrupt: 2,
      payload: { ids: list.map((f) => f.id) },
    });
  }
  return out;
}

/** 订阅连续 60 天没有对应 App 的使用记录。usageDays: App 名 → 距上次使用的天数。 */
export function subscriptionWaste(facts: Fact[], usageDays: Record<string, number>): Candidate[] {
  const out: Candidate[] = [];
  for (const f of facts) {
    if (f.kind !== 'money' || f.attrs['moneyKind'] !== 'subscription') continue;
    const name = String(f.attrs['counterparty'] ?? '');
    const idle = usageDays[name];
    if (idle === undefined || idle < 60) continue;
    out.push({
      key: `sub:${f.id}`,
      origin: 'detector',
      category: 'money',
      title: `「${name}」已经 ${idle} 天没打开，每月 ${yuan(cents(f))}，要取消吗`,
      loss: 2,
      confidence: 0.7,
      interrupt: 1,
      payload: { factId: f.id },
    });
  }
  return out;
}

/** 汇总。 */
export function detectAll(facts: Fact[], now: Date, usageDays: Record<string, number> = {}): Candidate[] {
  return [
    ...docExpiry(facts, now),
    ...spendAnomaly(facts, now),
    ...healthFollowup(facts, now),
    ...duplicatePurchase(facts, now),
    ...subscriptionWaste(facts, usageDays),
  ];
}
