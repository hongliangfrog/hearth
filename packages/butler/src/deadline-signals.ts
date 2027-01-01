/*
 * 截止信号抽取（需求 8.2）：账单、缴费、预约、证件类的文字里，找出"过了就出事"的时间，写入 matter.deadline_at，
 * 接入 7/3/1 天 + 到点的截止兜底（DeadlineGuard，不依赖模型）。
 *
 * 已有的结构化信号（信用卡账单、火车票、医院预约）在 ingest.ts 里直接写了 deadline_at；
 * 这里补上自由文字里的：物业费 / 水电燃气 / 学费 / 保险到期 / 证件到期 / 年检 / 房租 等。
 * 规则抽取：确定、可测；只在同时命中"事项词 + 日期"时才产生截止，宁可漏判也不乱加截止。
 */

export type DeadlineKind = 'fee' | 'insurance' | 'document' | 'inspection' | 'rent' | 'appointment';

export interface DeadlineHit {
  kind: DeadlineKind;
  /** 事项（用作事务标题的一部分） */
  what: string;
  /** 本地日期 YYYY-MM-DD */
  date: string;
  /** 可选的金额 */
  amount?: number;
}

interface Rule {
  kind: DeadlineKind;
  what: string;
  re: RegExp;
}

const RULES: readonly Rule[] = [
  { kind: 'fee', what: '物业费', re: /物业费|物业管理费/ },
  { kind: 'fee', what: '水电燃气费', re: /电费|水费|燃气费|煤气费|天然气费|供暖费|取暖费/ },
  { kind: 'fee', what: '宽带话费', re: /宽带|话费|流量费/ },
  { kind: 'fee', what: '学校费用', re: /学费|研学费|校服费|班费|托管费|餐费|保育费/ },
  { kind: 'rent', what: '房租', re: /房租|租金/ },
  { kind: 'insurance', what: '保险续保', re: /保险.{0,6}(到期|续保|失效)|续保|保单.{0,6}到期/ },
  { kind: 'document', what: '证件到期', re: /(身份证|护照|驾驶证|驾照|行驶证|签证|居住证|通行证).{0,8}(到期|过期|有效期)/ },
  { kind: 'inspection', what: '年检', re: /年检|年审|车辆检验/ },
];

const DATE_PATTERNS: Array<{ re: RegExp; parse: (m: RegExpExecArray, today: string) => string | undefined }> = [
  // 2026-10-15 / 2026/10/15 / 2026年10月15日
  { re: /(20\d{2})[-/.年](\d{1,2})[-/.月](\d{1,2})日?/, parse: (m) => ymd(+(m[1] ?? ''), +(m[2] ?? ''), +(m[3] ?? '')) },
  // 10月15日 / 10月15号 / 10-15
  { re: /(\d{1,2})月(\d{1,2})[日号]?/, parse: (m, today) => fromMonthDay(+(m[1] ?? ''), +(m[2] ?? ''), today) },
  // 本月底 / 月底 / 这个月底
  { re: /(?:本|这个|当)?月底/, parse: (_m, today) => endOfMonth(today) },
  // 下周X / 本周X（只到天，取最近一次）
  { re: /(下|本|这)周([一二三四五六日天])/, parse: (m, today) => weekday(m[1] ?? '', m[2] ?? '', today) },
  // N天内 / N日内 / N天后
  { re: /(\d{1,2})[天日]内/, parse: (m, today) => addDays(today, +(m[1] ?? '')) },
  { re: /(\d{1,2})[天日]后/, parse: (m, today) => addDays(today, +(m[1] ?? '')) },
];

/** 看起来是"截止"语气的触发词：出现才算（避免"上个月交过物业费"误判）。 */
const DEADLINE_CUE = /(前|之前|截止|到期|缴纳|缴费|交费|交清|还款|续费|续保|最晚|限期|逾期|滞纳|过期)/;
/** 已经办完的语气：不产生截止。 */
const DONE_CUE = /(已缴|已交|已还|缴费成功|支付成功|已完成|已续保|续费成功)/;

const pad = (n: number): string => String(n).padStart(2, '0');
function ymd(y: number, m: number, d: number): string | undefined {
  if (m < 1 || m > 12 || d < 1 || d > 31) return undefined;
  const dt = new Date(Date.UTC(y, m - 1, d));
  if (dt.getUTCMonth() !== m - 1) return undefined;
  return `${y}-${pad(m)}-${pad(d)}`;
}
function fromMonthDay(m: number, d: number, today: string): string | undefined {
  const y = +today.slice(0, 4);
  const cand = ymd(y, m, d);
  if (!cand) return undefined;
  // 月日已经过去很久（> 60 天前）视为明年；刚过的保留（可能是已逾期）
  const diff = (Date.parse(cand) - Date.parse(today)) / 86_400_000;
  return diff < -60 ? ymd(y + 1, m, d) : cand;
}
function endOfMonth(today: string): string {
  const y = +today.slice(0, 4);
  const m = +today.slice(5, 7);
  const last = new Date(Date.UTC(y, m, 0)).getUTCDate();
  return `${y}-${pad(m)}-${pad(last)}`;
}
function addDays(today: string, n: number): string {
  return new Date(Date.parse(today) + n * 86_400_000).toISOString().slice(0, 10);
}
function weekday(which: string, dayCn: string, today: string): string {
  const map: Record<string, number> = { 日: 0, 天: 0, 一: 1, 二: 2, 三: 3, 四: 4, 五: 5, 六: 6 };
  const target = map[dayCn] ?? 1;
  const cur = new Date(`${today}T00:00:00Z`);
  const curDow = cur.getUTCDay();
  let delta = target - curDow;
  if (which === '下') delta += 7;
  else if (delta < 0) delta += 7;
  return addDays(today, delta);
}

/** 文字里的金额（¥1234 / 1234 元）。导出供 doc-extract.ts 复用（R05 W4.1）。 */
export function amountOf(text: string): number | undefined {
  const m = /(?:¥|￥|人民币|RMB)\s*(\d+(?:\.\d{1,2})?)|(\d+(?:\.\d{1,2})?)\s*元/.exec(text);
  const v = m ? Number(m[1] ?? m[2]) : NaN;
  return Number.isFinite(v) && v > 0 && v < 10_000_000 ? v : undefined;
}

/**
 * 从一段文字里抽截止。today 为家庭时区的今天（YYYY-MM-DD）。
 * 命中条件：事项词 + 截止语气 + 一个能解析的日期；文字里有"已缴"等办完语气则不产生。
 */
export function extractDeadline(text: string, today: string): DeadlineHit | undefined {
  if (DONE_CUE.test(text) || !DEADLINE_CUE.test(text)) return undefined;
  const rule = RULES.find((r) => r.re.test(text));
  if (!rule) return undefined;
  for (const p of DATE_PATTERNS) {
    const m = p.re.exec(text);
    if (!m) continue;
    const date = p.parse(m, today);
    if (!date) continue;
    return { kind: rule.kind, what: rule.what, date, amount: amountOf(text) };
  }
  return undefined;
}

/** 截止时刻：当天 20:00 本地时间（和账单一致）。返回 "YYYY-MM-DD 20:00"，交给 parseUserTime。 */
export function deadlineLocal(hit: DeadlineHit): string {
  return `${hit.date} 20:00`;
}

/** 事务标题 / 详情。 */
export function deadlineMatterText(hit: DeadlineHit): { title: string; detail: string } {
  const amount = hit.amount !== undefined ? `¥${hit.amount}` : '';
  const dateCn = `${hit.date.slice(5, 7).replace(/^0/, '')}月${hit.date.slice(8, 10).replace(/^0/, '')}日`;
  return {
    title: `${hit.what}`,
    detail: [amount, `${dateCn}前`].filter(Boolean).join(' · '),
  };
}
