/*
 * 主动发现的确定性检测器（需求 28.2、28.3）：不依赖模型、可复现。
 * 每个检测器是纯函数：数据快照 → 候选发现。是否投放、排序、去重由 Discovery 决定。
 */
import type { CalendarEvent, InsightAction, InsightEvidence, Matter, Txn } from '@hearth/store';

export interface Snapshot {
  now: Date;
  timezone: string;
  /** 近 120 天账目 */
  txns: Txn[];
  /** 进行中的事务 */
  matters: Matter[];
  /** 事务最近一次推进时间（matterId → ISO） */
  lastEventAt: Record<string, string>;
  /** 未来 14 天日程 */
  events: CalendarEvent[];
  /** 家庭档案 */
  profile: Array<{ category: string; key: string; value: string }>;
  /** 本月预算执行情况 */
  budgets: Array<{ category: string; monthlyAmount: number; spent: number; forecast: number }>;
  /** 近 14 天截图 / 通知文字（承诺检测） */
  texts: Array<{ ref: string; text: string; at: string }>;
}

export interface Candidate {
  kind: string;
  subject: string;
  keyDate?: string;
  title: string;
  body: string;
  evidence: InsightEvidence[];
  impact: number;
  urgency: number;
  confidence: number;
  actions: InsightAction[];
}

const DAY = 86_400_000;
const yuan = (n: number) => `¥${n.toLocaleString('zh-CN', { maximumFractionDigits: 2 })}`;
const ymd = (d: Date) => d.toISOString().slice(0, 10);
const clamp = (x: number) => Math.max(0, Math.min(1, x));

/** 商户名归一（去掉“-xx店”“（北京）”这类后缀）。导出供测试。 */
export function normMerchant(m: string | null): string | null {
  if (!m) return null;
  return m
    .replace(/[（(][^）)]*[）)]/g, '')
    .replace(/[-·].*店$/, '')
    .replace(/(有限)?公司$/, '')
    .trim()
    .slice(0, 20) || null;
}

/**
 * 订阅与周期扣款：同一商户、金额相近（±5%）、间隔约 1 个月（25~35 天）至少 3 次。
 * 下次扣款在 7 天内的，提醒“要不要继续订”。
 */
export function detectSubscriptions(s: Snapshot): Candidate[] {
  const groups = new Map<string, Txn[]>();
  for (const t of s.txns) {
    if (t.direction !== 'out') continue;
    const m = normMerchant(t.merchant);
    if (!m) continue;
    const key = `${m}|${Math.round(t.amount)}`;
    let list = groups.get(key);
    if (!list) {
      list = [];
      groups.set(key, list);
    }
    list.push(t);
  }
  const out: Candidate[] = [];
  for (const [key, list] of groups) {
    if (list.length < 3) continue;
    const sorted = [...list].sort((a, b) => a.occurredAt.localeCompare(b.occurredAt));
    const gaps: number[] = [];
    for (let i = 1; i < sorted.length; i++) {
      const cur = sorted[i];
      const prev = sorted[i - 1];
      if (!cur || !prev) continue;
      gaps.push((Date.parse(cur.occurredAt) - Date.parse(prev.occurredAt)) / DAY);
    }
    const monthly = gaps.filter((g) => g >= 25 && g <= 35).length >= sorted.length - 2;
    if (!monthly) continue;
    const last = sorted[sorted.length - 1];
    if (!last) continue;
    const avgGap = gaps.reduce((a, b) => a + b, 0) / gaps.length;
    const next = new Date(Date.parse(last.occurredAt) + avgGap * DAY);
    const days = (next.getTime() - s.now.getTime()) / DAY;
    if (days < -3 || days > 7) continue;
    const merchant = key.split('|')[0] ?? '';
    out.push({
      kind: 'money.subscription',
      subject: merchant,
      keyDate: ymd(next),
      title: `${merchant} 每月扣 ${yuan(last.amount)}，约 ${Math.max(0, Math.round(days))} 天后再扣`,
      body: `已连续扣款 ${sorted.length} 次，一年约 ${yuan(last.amount * 12)}。还在用的话不用管；不用了可以在扣款前退订。`,
      evidence: sorted.slice(-3).map((t) => ({ ref: t.id, text: `${t.occurredAt.slice(0, 10)} ${yuan(t.amount)}` })),
      impact: clamp(last.amount * 12 / 600),
      urgency: clamp(1 - days / 7),
      confidence: 0.85,
      actions: [
        { label: '还在用', delegate: `记住：${merchant} 的订阅我还在用，以后不用提醒` },
        { label: '帮我退订', delegate: `帮我准备退订 ${merchant}：查清退订入口和步骤，打开对应页面让我确认` },
      ],
    });
  }
  return out;
}

/** 预算超支趋势：按当前速度月底会超出 10% 以上，且月份已过三分之一。 */
export function detectBudgetTrend(s: Snapshot): Candidate[] {
  const day = Number(new Intl.DateTimeFormat('en-CA', { timeZone: s.timezone, day: 'numeric' }).format(s.now));
  if (day < 10) return [];
  return s.budgets
    .filter((b) => b.monthlyAmount > 0 && b.forecast > b.monthlyAmount * 1.1)
    .map((b) => {
      const over = b.forecast - b.monthlyAmount;
      return {
        kind: 'money.budget',
        subject: b.category,
        keyDate: ymd(s.now).slice(0, 7),
        title: `${b.category === '*' ? '本月总支出' : b.category}按现在的速度会超预算 ${yuan(over)}`,
        body: `预算 ${yuan(b.monthlyAmount)}，已花 ${yuan(b.spent)}，预计月底 ${yuan(b.forecast)}。`,
        evidence: [{ ref: `budget:${b.category}`, text: `已花 ${yuan(b.spent)}` }],
        impact: clamp(over / b.monthlyAmount),
        urgency: clamp(day / 31),
        confidence: 0.75,
        actions: [
          { label: '看看花在哪', delegate: `分析本月${b.category === '*' ? '' : b.category}支出花在哪，给我两三条能省的建议` },
          { label: '调高预算', delegate: `把本月${b.category === '*' ? '总' : b.category}预算调到 ${Math.ceil(b.forecast / 100) * 100}` },
        ],
      };
    });
}

/** 日程冲突与过载：同时段重叠；某天日程 ≥ 5 个。 */
export function detectCalendar(s: Snapshot): Candidate[] {
  const out: Candidate[] = [];
  const timed = s.events.filter((e) => !e.allDay).sort((a, b) => a.startAt.localeCompare(b.startAt));
  for (let i = 0; i < timed.length; i++) {
    for (let j = i + 1; j < timed.length; j++) {
      const a = timed[i];
      const b = timed[j];
      if (!a || !b) continue;
      if (b.startAt >= a.endAt) break;
      const start = new Date(b.startAt);
      const hours = (start.getTime() - s.now.getTime()) / 3_600_000;
      if (hours < 0) continue;
      out.push({
        kind: 'time.conflict',
        subject: `${a.eventId}|${b.eventId}`,
        keyDate: ymd(start),
        title: `${a.title} 和 ${b.title} 时间冲突`,
        body: `${a.startAt.slice(5, 16).replace('T', ' ')} 起两件事重叠。`,
        evidence: [
          { ref: `calendar:${a.eventId}`, text: a.title },
          { ref: `calendar:${b.eventId}`, text: b.title },
        ],
        impact: 0.6,
        urgency: clamp(1 - hours / (7 * 24)),
        confidence: 0.95,
        actions: [{ label: '帮我想办法', delegate: `${a.title} 和 ${b.title} 冲突了，帮我分析该改哪个，并起草改约的消息` }],
      });
    }
  }
  const byDay = new Map<string, CalendarEvent[]>();
  for (const e of s.events) {
    const d = new Intl.DateTimeFormat('en-CA', { timeZone: s.timezone }).format(new Date(e.startAt));
    let list = byDay.get(d);
    if (!list) {
      list = [];
      byDay.set(d, list);
    }
    list.push(e);
  }
  for (const [d, list] of byDay) {
    if (list.length < 5) continue;
    out.push({
      kind: 'time.overload',
      subject: d,
      keyDate: d,
      title: `${d.slice(5)} 有 ${list.length} 个安排，比较满`,
      body: list.map((e) => e.title).slice(0, 6).join('、'),
      evidence: list.slice(0, 3).map((e) => ({ ref: `calendar:${e.eventId}`, text: e.title })),
      impact: 0.4,
      urgency: 0.5,
      confidence: 0.9,
      actions: [{ label: '帮我排一排', delegate: `${d} 安排太满，帮我看哪些可以挪走，给出建议` }],
    });
  }
  return out;
}

/** 停滞与临期无进展：进行中 14 天无推进；截止 3 天内但下一步还没定。 */
export function detectStalled(s: Snapshot): Candidate[] {
  const out: Candidate[] = [];
  for (const m of s.matters) {
    if (m.status !== 'open' || m.phase === 'paused') continue;
    const last = Date.parse(s.lastEventAt[m.id] ?? m.updatedAt);
    const idle = (s.now.getTime() - last) / DAY;
    const deadline = m.deadlineAt ?? m.dueAt;
    const left = deadline ? (Date.parse(deadline) - s.now.getTime()) / DAY : null;
    if (deadline && left !== null && left >= 0 && left <= 3 && !m.nextAction) {
      out.push({
        kind: 'matter.deadline_no_progress',
        subject: m.id,
        keyDate: deadline.slice(0, 10),
        title: `「${m.title}」${Math.ceil(left)} 天内到期，还没有下一步`,
        body: m.detail ?? '',
        evidence: [{ ref: m.id, text: m.title }],
        impact: 0.7,
        urgency: clamp(1 - left / 3),
        confidence: 0.9,
        actions: [
          { label: '交给管家', delegate: `「${m.title}」快到期了，交给你办，先给我一个计划` },
          { label: '我来办', delegate: `「${m.title}」我自己办，帮我设个明早的提醒` },
        ],
      });
    } else if (idle >= 14) {
      out.push({
        kind: 'matter.stalled',
        subject: m.id,
        keyDate: ymd(new Date(last)),
        title: `「${m.title}」${Math.round(idle)} 天没有进展`,
        body: m.waitingOn ? `在等${m.waitingOn}。` : '',
        evidence: [{ ref: m.id, text: m.title }],
        impact: 0.4,
        urgency: clamp(idle / 30),
        confidence: 0.8,
        actions: [
          { label: '推进一下', delegate: `「${m.title}」停了很久，帮我看现在卡在哪、下一步该做什么` },
          { label: '不用管了', tool: 'matter_update', args: { id: m.id, status: 'dismissed' } },
        ],
      });
    }
  }
  return out;
}

const EXPIRY_KEYS = /(到期|有效期|过期|截止)/;

/** 档案里的证件、保单、合同到期（60 天内）。 */
export function detectExpiring(s: Snapshot): Candidate[] {
  const out: Candidate[] = [];
  for (const f of s.profile) {
    if (!EXPIRY_KEYS.test(f.key)) continue;
    const m = /(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})/.exec(f.value);
    if (!m) continue;
    const date = new Date(`${m[1] ?? ''}-${(m[2] ?? '').padStart(2, '0')}-${(m[3] ?? '').padStart(2, '0')}T00:00:00Z`);
    const days = (date.getTime() - s.now.getTime()) / DAY;
    if (days < -1 || days > 60) continue;
    out.push({
      kind: 'doc.expiring',
      subject: `${f.category}:${f.key}`,
      keyDate: ymd(date),
      title: `${f.key.replace(EXPIRY_KEYS, '')}还有 ${Math.max(0, Math.round(days))} 天到期`,
      body: `${f.category}·${f.key}：${f.value}`,
      evidence: [{ ref: `profile:${f.category}:${f.key}`, text: f.value }],
      impact: 0.8,
      urgency: clamp(1 - days / 60),
      confidence: 0.9,
      actions: [{ label: '交给管家', delegate: `${f.key}快到期了，交给你办：查清要准备什么、去哪办，给我计划` }],
    });
  }
  return out;
}

const PROMISE = /(我|咱)(明天|后天|今晚|周[一二三四五六日天]|下周|月底|这周)[^。！？\n]{0,12}(给你|发你|转你|还你|交|带|回复|过去|帮你)/;

/** 承诺未入账：截图 / 通知里“我明天发你”这类话，账本里找不到对应的事。 */
export function detectPromises(s: Snapshot): Candidate[] {
  const out: Candidate[] = [];
  const titles = s.matters.map((m) => m.title).join('|');
  for (const t of s.texts) {
    const m = PROMISE.exec(t.text);
    if (!m) continue;
    const phrase = m[0].slice(0, 30);
    const core = phrase.replace(/^(我|咱)/, '').slice(0, 6);
    if (titles.includes(core)) continue;
    out.push({
      kind: 'promise.unlogged',
      subject: phrase,
      keyDate: t.at.slice(0, 10),
      title: `你答应过“${phrase}”，还没记下来`,
      body: '来自你交给管家的截图 / 通知。要不要记成待办，到时提醒你？',
      evidence: [{ ref: t.ref, text: phrase }],
      impact: 0.5,
      urgency: 0.7,
      confidence: 0.6,
      actions: [
        { label: '记成待办', delegate: `把“${phrase}”记成待办，按里面说的时间提醒我` },
        { label: '不用', delegate: '这条不用记' },
      ],
    });
  }
  return out;
}

export const DETECTORS: ReadonlyArray<(s: Snapshot) => Candidate[]> = [
  detectSubscriptions,
  detectBudgetTrend,
  detectCalendar,
  detectStalled,
  detectExpiring,
  detectPromises,
];
