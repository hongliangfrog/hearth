import { createHash } from 'node:crypto';
import { parseUserTime } from '@hearth/core';
import { categorize } from './categories.js';

/*
 * 账单导入（docs/CAPABILITY_GAPS.md 3）：支付宝、微信支付、银行导出的 CSV 账单 → 标准交易。
 * 短信只覆盖一部分消费（很多银行不发小额短信、微信零钱没有短信），账单文件补全完整收支。
 *
 * 只解析，不入库；入库由 FinanceRepo.importTxn 负责（与短信记账自动去重）。
 * 格式按 2026 年各家导出的 CSV 编写；表头变化时用“按列名定位”兜底，不依赖固定列序。
 */

export type StatementSource = 'alipay' | 'wechat' | 'bank' | 'auto';

export interface ParsedTxn {
  externalId: string;
  direction: 'out' | 'in';
  amount: number;
  merchant?: string;
  category: string;
  occurredAt: string;
  note?: string;
}

export interface ParseResult {
  source: Exclude<StatementSource, 'auto'>;
  txns: ParsedTxn[];
  /** 跳过的行（退款中、不计收支、转入余额宝等），用于告诉主人“有 N 行没有导入” */
  skipped: number;
}

/** 解析一行 CSV（支持引号内的逗号与转义双引号）。 */
export function parseCsvLine(line: string): string[] {
  const out: string[] = [];
  let cur = '';
  let quoted = false;
  for (let i = 0; i < line.length; i++) {
    const c = line[i];
    if (quoted) {
      if (c === '"' && line[i + 1] === '"') {
        cur += '"';
        i++;
      } else if (c === '"') quoted = false;
      else cur += c;
    } else if (c === '"') quoted = true;
    else if (c === ',') {
      out.push(cur.trim());
      cur = '';
    } else cur += c;
  }
  out.push(cur.trim());
  // 微信导出的单元格常带制表符或全角空格
  return out.map((v) => v.replace(/^[\t\u3000 ]+|[\t\u3000 ]+$/g, ''));
}

const num = (s: string | undefined) => {
  const v = Number((s ?? '').replace(/[¥￥,\s元]/g, ''));
  return Number.isFinite(v) ? Math.abs(v) : NaN;
};

const idOf = (source: string, ...parts: Array<string | number | undefined>) =>
  `${source}:${createHash('sha256').update(parts.join('|')).digest('hex').slice(0, 32)}`;

/** 找到表头行：包含全部关键列名的第一行。 */
function findHeader(
  lines: string[],
  required: string[],
): { index: number; cols: string[] } | undefined {
  for (let i = 0; i < Math.min(lines.length, 40); i++) {
    const cols = parseCsvLine(lines[i] ?? '');
    if (required.every((r) => cols.some((c) => c.includes(r)))) return { index: i, cols };
  }
  return undefined;
}

const col = (cols: string[], ...names: string[]) =>
  cols.findIndex((c) => names.some((n) => c.includes(n)));

function toIso(raw: string, tz: string): string | undefined {
  const s = raw.trim().replace(/\//g, '-');
  if (!/^\d{4}-\d{1,2}-\d{1,2}/.test(s)) return undefined;
  const [date, time = '12:00'] = s.split(/\s+/);
  const [y, m, d] = (date ?? '').split('-');
  const hm = time.slice(0, 5);
  try {
    return parseUserTime(
      `${y}-${m?.padStart(2, '0')}-${d?.padStart(2, '0')} ${hm}`,
      tz,
    ).toISOString();
  } catch {
    return undefined;
  }
}

/** 支付宝交易明细：交易时间, 交易分类, 交易对方, …, 收/支, 金额, 收/付款方式, 交易状态, 交易订单号, … */
function parseAlipay(lines: string[], tz: string): ParseResult | undefined {
  const h = findHeader(lines, ['交易时间', '收/支', '金额']);
  if (!h) return undefined;
  const c = h.cols;
  const iTime = col(c, '交易时间');
  const iIo = col(c, '收/支');
  const iAmt = col(c, '金额');
  const iWho = col(c, '交易对方');
  const iGoods = col(c, '商品说明', '商品名称');
  const iStatus = col(c, '交易状态');
  const iNo = col(c, '交易订单号', '交易号');
  const iCat = col(c, '交易分类');
  const txns: ParsedTxn[] = [];
  let skipped = 0;
  for (const line of lines.slice(h.index + 1)) {
    const v = parseCsvLine(line);
    if (v.length < c.length - 2) continue;
    const io = v[iIo] ?? '';
    const status = v[iStatus] ?? '';
    const amount = num(v[iAmt]);
    const at = toIso(v[iTime] ?? '', tz);
    // 不计收支（余额宝转入、信用卡还款）、交易关闭、退款中：跳过
    if (
      !at ||
      !Number.isFinite(amount) ||
      amount === 0 ||
      !/支出|收入/.test(io) ||
      /关闭|失败|退款/.test(status)
    ) {
      skipped++;
      continue;
    }
    const merchant = v[iWho] || undefined;
    const text = `${merchant ?? ''} ${v[iGoods] ?? ''} ${v[iCat] ?? ''}`;
    txns.push({
      externalId: v[iNo] ? `alipay:${v[iNo]}` : idOf('alipay', at, amount, merchant),
      direction: io.includes('收入') ? 'in' : 'out',
      amount,
      merchant,
      category: io.includes('收入') ? '收入' : categorize(merchant, text),
      occurredAt: at,
      note: v[iGoods] || undefined,
    });
  }
  return { source: 'alipay', txns, skipped };
}

/** 微信支付账单流水：交易时间, 交易类型, 交易对方, 商品, 收/支, 金额(元), 支付方式, 当前状态, 交易单号, … */
function parseWechat(lines: string[], tz: string): ParseResult | undefined {
  const h = findHeader(lines, ['交易时间', '交易类型', '收/支']);
  if (!h) return undefined;
  const c = h.cols;
  const iTime = col(c, '交易时间');
  const iType = col(c, '交易类型');
  const iWho = col(c, '交易对方');
  const iGoods = col(c, '商品');
  const iIo = col(c, '收/支');
  const iAmt = col(c, '金额');
  const iStatus = col(c, '当前状态');
  const iNo = col(c, '交易单号');
  const txns: ParsedTxn[] = [];
  let skipped = 0;
  for (const line of lines.slice(h.index + 1)) {
    const v = parseCsvLine(line);
    if (v.length < c.length - 2) continue;
    const io = v[iIo] ?? '';
    const amount = num(v[iAmt]);
    const at = toIso(v[iTime] ?? '', tz);
    const status = v[iStatus] ?? '';
    // “/”表示不计收支（零钱提现、转入零钱通）
    if (
      !at ||
      !Number.isFinite(amount) ||
      amount === 0 ||
      !/支出|收入/.test(io) ||
      /已全额退款|已退款|对方已退还/.test(status)
    ) {
      skipped++;
      continue;
    }
    const merchant = v[iWho] && v[iWho] !== '/' ? v[iWho] : undefined;
    const goods = v[iGoods] && v[iGoods] !== '/' ? v[iGoods] : undefined;
    const type = v[iType] ?? '';
    txns.push({
      externalId: v[iNo] ? `wechat:${v[iNo]}` : idOf('wechat', at, amount, merchant),
      direction: io.includes('收入') ? 'in' : 'out',
      amount,
      merchant,
      category: io.includes('收入')
        ? '收入'
        : /转账|红包/.test(type)
          ? '转账'
          : categorize(merchant, `${goods ?? ''} ${type}`),
      occurredAt: at,
      note: goods,
    });
  }
  return { source: 'wechat', txns, skipped };
}

/**
 * 通用银行流水：需要有日期列和金额列（或“支出 / 收入”两列），商户列可选（摘要 / 对方户名 / 交易描述）。
 * 单列金额时正数为收入、负数为支出（多数银行的导出约定）。
 */
function parseBank(lines: string[], tz: string): ParseResult | undefined {
  const h =
    findHeader(lines, ['日期', '金额']) ??
    findHeader(lines, ['日期', '支出']) ??
    findHeader(lines, ['时间', '金额']);
  if (!h) return undefined;
  const c = h.cols;
  const iTime = col(c, '交易日期', '记账日期', '日期', '时间');
  const iAmt = col(c, '交易金额', '金额');
  const iOut = col(c, '支出');
  const iIn = col(c, '收入', '存入');
  const iWho = col(c, '对方户名', '交易对方', '商户', '交易描述', '摘要', '附言');
  const txns: ParsedTxn[] = [];
  let skipped = 0;
  for (const line of lines.slice(h.index + 1)) {
    const v = parseCsvLine(line);
    if (v.length < 2) continue;
    const at = toIso(v[iTime] ?? '', tz);
    let direction: 'out' | 'in';
    let amount: number;
    if (iOut >= 0 && num(v[iOut]) > 0) {
      direction = 'out';
      amount = num(v[iOut]);
    } else if (iIn >= 0 && num(v[iIn]) > 0) {
      direction = 'in';
      amount = num(v[iIn]);
    } else {
      const raw = (v[iAmt] ?? '').replace(/[¥￥,\s元]/g, '');
      amount = Math.abs(Number(raw));
      direction = raw.startsWith('-') ? 'out' : 'in';
    }
    if (!at || !Number.isFinite(amount) || amount === 0) {
      skipped++;
      continue;
    }
    const merchant = iWho >= 0 ? v[iWho] || undefined : undefined;
    txns.push({
      externalId: idOf('bank', at, direction, amount, merchant, v.join('|')),
      direction,
      amount,
      merchant,
      category: direction === 'in' ? '收入' : categorize(merchant, merchant ?? ''),
      occurredAt: at,
    });
  }
  return { source: 'bank', txns, skipped };
}

/** 解析账单文本（已解码为 UTF-8；支付宝导出为 GBK 时由调用方先转码）。 */
export function parseStatement(
  content: string,
  source: StatementSource,
  timezone: string,
): ParseResult {
  const lines = content
    .replace(/^\uFEFF/, '')
    .split(/\r?\n/)
    .filter((l) => l.trim() !== '');
  const order: Array<(l: string[], tz: string) => ParseResult | undefined> =
    source === 'alipay'
      ? [parseAlipay]
      : source === 'wechat'
        ? [parseWechat]
        : source === 'bank'
          ? [parseBank]
          : // 自动识别：微信的表头包含“交易类型”，先试它
            [parseWechat, parseAlipay, parseBank];
  for (const parse of order) {
    const r = parse(lines, timezone);
    if (r && r.txns.length + r.skipped > 0) return r;
  }
  return { source: source === 'auto' ? 'bank' : source, txns: [], skipped: 0 };
}
