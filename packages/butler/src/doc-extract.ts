/*
 * 文档转写抽取（R05 W4.1，需求 9.1、9.2、9.3）。
 *
 * 输入是 OCR / 视觉模型转写出来的文字（账单截图、证件照片、合同扫描件、处方单、学校通知）。
 * 输出是结构化字段，供 doc_ingest 工具落地。
 *
 * 三条硬规矩：
 * 1. 敏感件（合同 / 处方 / 证件）只写**结构信息**（有几条条款、几种药品、证件到期日），
 *    绝不给法律或医疗判断——那是主人和专业人士的事。
 * 2. 完整证件号、银行卡号一律不进摘要：`maskSecrets` 只保留末 4 位。
 * 3. 规则抽取，不用模型：确定、可测、不花钱；抽不出来就留空，宁可漏判也不乱填。
 */
import { amountOf, extractDeadline } from './deadline-signals.js';
import type { DeadlineHit } from './deadline-signals.js';

export type DocType =
  | 'bill'
  | 'receipt'
  | 'contract'
  | 'id_card'
  | 'prescription'
  | 'school_notice'
  | 'other';

export interface DocFields {
  type: DocType;
  /** ≤ 60 字，用于事务标题 */
  title: string;
  amount?: number;
  /** YYYY-MM-DD */
  dueDate?: string;
  counterparty?: string;
  /** ≤ 200 字，已隐去证件号 / 卡号 */
  summary: string;
  deadline?: DeadlineHit;
  /** 身份证 / 处方 / 合同：true */
  sensitive: boolean;
}

const LABEL: Readonly<Record<DocType, string>> = {
  bill: '账单',
  receipt: '付款凭证',
  contract: '合同',
  id_card: '证件',
  prescription: '处方',
  school_notice: '学校通知',
  other: '文件',
};

/** 这三种要额外谨慎：内容本身敏感，且不能替主人下判断。 */
const SENSITIVE: ReadonlySet<DocType> = new Set<DocType>(['contract', 'id_card', 'prescription']);

interface Cue {
  re: RegExp;
  w: number;
}
interface Candidate {
  type: DocType;
  cues: readonly Cue[];
}

/** 打分表：越靠前越具体，同分时按此顺序取胜（敏感件优先，避免合同被当成普通账单）。 */
const CANDIDATES: readonly Candidate[] = [
  {
    type: 'id_card',
    cues: [
      { re: /居民身份证|居民身份號|公民身份号码|临时身份证/, w: 5 },
      { re: /社会保障卡|社保卡|居住证|通行证|护照|驾驶证|行驶证|准驾车型/, w: 3 },
      { re: /中华人民共和国\s*(居民|护照|通行证)/, w: 2 },
      { re: /(?:签发|发证|登记)机关|公安局.{0,6}分局/, w: 2 },
    ],
  },
  {
    type: 'prescription',
    cues: [
      { re: /处方|Rp\.?|Rx\b/, w: 5 },
      { re: /用法用量|每日(?:三|两|2|3)次|饭前|饭后|口服|皮下注射|雾化/, w: 3 },
      { re: /医师(?:签名|意见)?|门诊号|住院号|临床诊断|药品(?:名称|品名)/, w: 3 },
      { re: /(胶囊|片剂|注射液|口服液|滴丸|软膏|冲剂|颗粒)(?:\s*[x×*]\s*\d+)?/, w: 2 },
    ],
  },
  {
    type: 'contract',
    cues: [
      { re: /合同|协议|合约|意向书/, w: 4 },
      { re: /甲方|乙方|丙方|受托方|委托方|承租方|出租方/, w: 3 },
      { re: /第[一二三四五六七八九十百零〇\d]{1,6}条|违约责任|争议解决|不可抗力|签章|盖章|签署/, w: 3 },
    ],
  },
  {
    type: 'school_notice',
    cues: [
      { re: /致家长|家长(?:同志|您好)|班主任|家长会上|家长会/, w: 5 },
      { re: /小学|中学|幼儿园|学校|年级|班级|同学/, w: 3 },
      { re: /通知|告|回执|作业|缴费|校服|研学|餐费/, w: 2 },
    ],
  },
  {
    type: 'receipt',
    cues: [
      { re: /收据|发票|电子发票|回单|小票|凭证/, w: 5 },
      { re: /支付成功|付款成功|已支付|已付款|交易成功|实付|收款成功|缴费成功/, w: 4 },
      { re: /开票金额|税额|纳税人识别号|收银员|订单号/, w: 2 },
    ],
  },
  {
    type: 'bill',
    cues: [
      { re: /账单|本期应还|应缴|待缴|欠费|滞纳金|逾期/, w: 5 },
      { re: /电费|水费|燃气费|煤气费|物业费|取暖费|宽带费|话费|学费|保费/, w: 3 },
      { re: /缴费|还款|到期|应缴金额|账单金额|消费明细/, w: 2 },
    ],
  },
];

const COMPACT = /[ \t\r\f\v]+/g;

/** 摘要里必须消失的东西：完整证件号、银行卡号（含分组书写的）。 */
const SECRET_PATTERNS: readonly RegExp[] = [
  // 分组书写：6222 0212 3456 7890（分隔符必须是空格或连字符，不会误伤日期）
  /\d{4}[ -]\d{4}[ -]\d{4}[ -]\d{1,4}(?![\d])/g,
  // 连续长数字：13–19 位（+ 校验位 X）——身份证 18、社保卡 18、银行卡 16–19
  /\d{13,19}[Xx]?(?!\d)/g,
];

/** 只保留末 4 位，其余打码（非数字分隔符一并吃掉）。 */
export function maskSecrets(text: string): string {
  let out = text;
  for (const re of SECRET_PATTERNS) {
    out = out.replace(re, (m) => `****${m.replace(/\D/g, '').slice(-4)}`);
  }
  return out;
}

/** 分类：关键词打分，最高分胜出；全为 0 时是 other。 */
export function classifyDoc(text: string): DocType {
  const t = text.replace(COMPACT, ' ');
  let bestType: DocType = 'other';
  let bestScore = 0;
  for (const c of CANDIDATES) {
    let score = 0;
    for (const cue of c.cues) if (cue.re.test(t)) score += cue.w;
    if (score > bestScore) {
      bestScore = score;
      bestType = c.type;
    }
  }
  return bestType;
}

const COUNTERPARTY: readonly RegExp[] = [
  /(?:收款方|收款单位|付款对象|缴费单位|开票方|销售方|服务方|商户名称|商户|客户名称|签发机关|发证机关|登记机关|甲方|乙方|出租方|承租方|学校名称|医院)[:：]?\s*([^\s，。；、:：()（）【】《》"“”]{2,24})/,
  /([^\s，。；、:：()（）【】《》"“”]{2,20}?(?:有限公司|公司|集团|银行|供电局|自来水公司|水务|燃气公司|电网|物业|事务所|医院|学校|幼儿园|小学|中学|大学|社区|居委会|街道办))/,
];

/** 对方是谁（收款方 / 商户 / 签约方 / 发证机关）。抽不出来就留空。 */
export function counterpartyOf(text: string): string | undefined {
  const t = text.replace(COMPACT, ' ');
  for (const re of COUNTERPARTY) {
    const m = re.exec(t);
    const v = m?.[1]?.trim();
    if (v && v.length >= 2) return v.slice(0, 24);
  }
  return undefined;
}

/** 「第X条」或编号行，用来给合同报结构（不含条款内容）。 */
export function clauseCount(text: string): number {
  const named = text.match(/第[一二三四五六七八九十百零〇\d]{1,6}条/g);
  if (named && named.length > 0) return new Set(named).size;
  const lines = text
    .split(/\n+/)
    .map((l) => l.trim())
    .filter((l) => /^\d{1,2}[.、)]\s*\S{2,}/.test(l));
  return lines.length;
}

const MED_FORM = /(胶囊|片剂|药片|片|注射液|注射剂|口服液|滴丸|丸剂|丸|颗粒|冲剂|散剂|软膏|乳膏|凝胶|贴剂|贴|栓|滴眼液|喷雾|糖浆|合剂)/;

/** 处方里有几种药：按“药剂行”计数，最多 30（多了说明是文本噪声）。 */
export function medicineCount(text: string): number {
  const lines = text
    .split(/[\n，、；;]| {2,}/)
    .map((l) => l.trim())
    .filter((l) => l.length >= 3 && MED_FORM.test(l) && /[\u4e00-\u9fa5A-Za-z]{2,}/.test(l));
  return Math.min(new Set(lines.map((l) => l.replace(/\d.*$/, '').trim())).size || 1, 30);
}

const ID_KINDS: ReadonlyArray<{ re: RegExp; name: string }> = [
  { re: /居民身份证|公民身份号码|临时身份证/, name: '居民身份证' },
  { re: /社会保障卡|社保卡/, name: '社会保障卡' },
  { re: /护照/, name: '护照' },
  { re: /驾驶证|驾照/, name: '驾驶证' },
  { re: /行驶证/, name: '行驶证' },
  { re: /港澳台居民居住证/, name: '港澳台居民居住证' },
  { re: /居住证/, name: '居住证' },
  { re: /通行证/, name: '通行证' },
];

/** 证件类型（不含证件号）。 */
export function idKindOf(text: string): string {
  return ID_KINDS.find((k) => k.re.test(text))?.name ?? '证件';
}

/** 「有效期至 2030-11-05」这类到期日。 */
const EXPIRY = /(?:有效期(?:限)?至|截止(?:日期|时间)?|到期日期?|有效期至)[:：]?\s*(20\d{2})[-/.年](\d{1,2})[-/.月](\d{1,2})日?/;
/** 「有效期限 2020.10.05-2040.10.05」：取区间右端。 */
const VALID_RANGE =
  /有效期限?[:：]?\s*20\d{2}[-/.年]\d{1,2}[-/.月]\d{1,2}日?\s*[-~～至到]+\s*(20\d{2})[-/.年](\d{1,2})[-/.月](\d{1,2})日?/;

const ymdOf = (y: string, mo: string, d: string): string | undefined => {
  const month = Number(mo);
  const day = Number(d);
  if (month < 1 || month > 12 || day < 1 || day > 31) return undefined;
  return `${y}-${String(month).padStart(2, '0')}-${String(day).padStart(2, '0')}`;
};

/** 「有效期至 2030-11-05」与「有效期限 …-…」这类到期日。 */
function expiryDate(text: string): string | undefined {
  const single = EXPIRY.exec(text);
  if (single) return ymdOf(single[1] ?? '', single[2] ?? '', single[3] ?? '');
  const range = VALID_RANGE.exec(text);
  if (range) return ymdOf(range[1] ?? '', range[2] ?? '', range[3] ?? '');
  return undefined;
}

const clip = (s: string, n: number): string => (s.length <= n ? s : `${s.slice(0, n - 1)}…`);

/** 取正文第一句像样的话（用于 other / school_notice 的摘要）。 */
function firstLine(text: string): string {
  const line = text
    .split(/[\n。；;]/)
    .map((l) => l.trim())
    .find((l) => l.length >= 6);
  return line ?? '';
}

/**
 * 从转写文字里抽出结构化字段。`today` 为家庭时区的今天（YYYY-MM-DD），
 * 相对日期（本月底、3 天内）以它为基准。
 */
export function extractDoc(text: string, today: string): DocFields {
  // 先隐号再折行：分段书写的卡号在换行折叠后仍可识别
  const masked = maskSecrets(text);
  const clean = masked.replace(COMPACT, ' ').trim();
  const type = classifyDoc(clean);
  const safe = clean;
  const counterparty = counterpartyOf(safe);
  const who = counterparty ? clip(counterparty, 24) : undefined;

  // 到期日：证件 / 合同看「有效期至」，账单类走截止信号抽取
  const explicitExpiry = expiryDate(safe);
  let deadline: DeadlineHit | undefined;
  if (type === 'bill' || type === 'receipt' || type === 'school_notice' || type === 'other') {
    deadline = extractDeadline(safe, today);
  }
  const dueDate =
    deadline?.date ??
    (type === 'id_card' || type === 'contract' || type === 'prescription' ? explicitExpiry : undefined);

  const amount = type === 'bill' || type === 'receipt' || type === 'contract' ? amountOf(safe) : undefined;

  let title: string;
  let summary: string;
  switch (type) {
    case 'bill':
      title = clip(`${who ?? ''}${LABEL.bill}`, 60);
      summary = clip(
        `${LABEL.bill}${who ? `：${who}` : ''}${amount !== undefined ? `，应缴 ¥${amount}` : ''}` +
          `${dueDate ? `，${dueDate} 前缴清` : ''}。${deadline ? `截止事项：${deadline.what}。` : ''}`,
        200,
      );
      break;
    case 'receipt':
      title = clip(`${who ?? ''}${LABEL.receipt}`, 60);
      summary = clip(
        `${LABEL.receipt}${who ? `：${who}` : ''}${amount !== undefined ? `，金额 ¥${amount}` : ''}` +
          `。这是一张已完成的凭据，只是留档，不需要再做什么。`,
        200,
      );
      break;
    case 'contract': {
      const clauses = clauseCount(safe);
      title = clip(`${who ? `${who}` : ''}合同${clauses ? `（${clauses}条）` : ''}`, 60);
      // 只报结构，不转述条款，更不给法律判断
      summary = clip(
        `这是一份${who ? `与${who}相关的` : ''}合同，识别到 ${clauses || '若干'} 条条款` +
          `${amount !== undefined ? `，涉及金额 ¥${amount}` : ''}${dueDate ? `，到期 / 有效期至 ${dueDate}` : ''}。` +
          `条款内容请你自己看原件确认——Hearth 不做法律判断，也不会替你签署。`,
        200,
      );
      break;
    }
    case 'prescription': {
      const meds = medicineCount(safe);
      title = clip(`${LABEL.prescription}${who ? `：${who}` : ''}`, 60);
      // 只报“几种药”，不解读用法、不建议加减药
      summary = clip(
        `这是一张${who ? `${who}的` : ''}处方，识别到 ${meds} 种药品${dueDate ? `，有效期到 ${dueDate}` : ''}。` +
          `用药请遵医嘱或问药师——Hearth 不做医疗判断，也不会替你决定吃不吃。`,
        200,
      );
      break;
    }
    case 'id_card': {
      const kind = idKindOf(safe);
      title = clip(`${kind}到期跟进`, 60);
      // 证件号一律不进摘要
      summary = clip(
        `已识别证件：${kind}${dueDate ? `，有效期至 ${dueDate}` : '，未识别到有效期'}。证件号码没有保存。`,
        200,
      );
      break;
    }
    case 'school_notice':
      title = clip(`${who ? `${who}的` : ''}学校通知`, 60);
      summary = clip(
        `${LABEL.school_notice}${who ? `（${who}）` : ''}${dueDate ? `：${dueDate} 前要办` : ''}。` +
          `${clip(firstLine(masked), 80)}`,
        200,
      );
      break;
    case 'other':
    default:
      title = clip(firstLine(masked) || LABEL.other, 60);
      summary = clip(
        `一段文字，识别不出是哪种文件：${clip(firstLine(masked), 150)}${dueDate ? `（提到日期 ${dueDate}）` : ''}`,
        200,
      );
      break;
  }

  const fields: DocFields = { type, title, summary, sensitive: SENSITIVE.has(type) };
  if (amount !== undefined) fields.amount = amount;
  if (dueDate) fields.dueDate = dueDate;
  if (who) fields.counterparty = who;
  if (deadline) fields.deadline = deadline;
  return fields;
}
