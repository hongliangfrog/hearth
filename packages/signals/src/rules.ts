import type { Extraction, ParcelState, TripFields } from './types.js';

/*
 * 规则抽取：格式固定的信息（取件码、金额、还款日、车次）用规则，不依赖模型。
 * 设计原则：宁可不识别（other），也不要识别错。每条规则都要求命中“强特征词”。
 * 安卓端 core/signals 按同样的规则实现（contracts/signals/README.md）。
 */

export interface ExtractContext {
  /** 用于补全“月-日”缺少的年份（本地日期 YYYY-MM-DD） */
  today: string;
}

// ---------------------------------------------------------------------------
// 工具函数
// ---------------------------------------------------------------------------

const pad = (n: number) => String(n).padStart(2, '0');

/** 解析金额：支持 “3,286.50”“3286.5元”“¥128”。 */
export function parseAmount(s: string): number | undefined {
  const n = Number(s.replace(/[,，\s]/g, ''));
  return Number.isFinite(n) ? n : undefined;
}

/**
 * 把“10月8日”“10-08”“2026年10月8日”“2026-10-08”补全为 YYYY-MM-DD。
 * 缺年份时取今天之后最近的一次（例如 1 月收到“12月25日”，指去年；12 月收到“1月5日”，指明年）。
 */
export function resolveDate(text: string, today: string): string | undefined {
  const full = /(\d{4})\s*[年/.-]\s*(\d{1,2})\s*[月/.-]\s*(\d{1,2})/.exec(text);
  if (full) return `${full[1]}-${pad(Number(full[2]))}-${pad(Number(full[3]))}`;
  const md = /(\d{1,2})\s*[月/.-]\s*(\d{1,2})\s*[日号]?/.exec(text);
  if (!md) return undefined;
  const month = Number(md[1]);
  const day = Number(md[2]);
  if (month < 1 || month > 12 || day < 1 || day > 31) return undefined;
  const [ty, tm] = today.split('-').map(Number) as [number, number];
  let year = ty;
  // 相差超过半年，按跨年处理
  if (month - tm > 6) year -= 1;
  else if (tm - month > 6) year += 1;
  return `${year}-${pad(month)}-${pad(day)}`;
}

function resolveTime(text: string): string | undefined {
  const m = /(\d{1,2})[:：](\d{2})/.exec(text);
  if (!m) return undefined;
  const h = Number(m[1]);
  const min = Number(m[2]);
  if (h > 23 || min > 59) return undefined;
  return `${pad(h)}:${pad(min)}`;
}

const first = (re: RegExp, text: string, group = 1): string | undefined =>
  re.exec(text)?.[group]?.trim();

// ---------------------------------------------------------------------------
// 验证码：永远不上报
// ---------------------------------------------------------------------------

const OTP =
  // 「验证密码」「短信密码」：中国移动开通业务的验证码就这么写（与手机 SignalFilter 同步，真机 20261029）
  /(验证码|校验码|动态码|动态密码|确认码|登录码|验证密码|短信密码|随机密码|动态口令|verification code|security code|\bOTP\b)/i;

export function isOtp(text: string): boolean {
  return OTP.test(text);
}

// ---------------------------------------------------------------------------
// 快递
// ---------------------------------------------------------------------------

const CARRIERS = [
  '顺丰',
  '京东',
  '中通',
  '圆通',
  '韵达',
  '申通',
  '极兔',
  '邮政',
  'EMS',
  '德邦',
  '菜鸟',
  '丰巢',
  '兔喜',
  '妈妈驿站',
];

function extractParcel(text: string): Extraction | undefined {
  // 取件码：“取件码3-2-1045”“凭 6-1-2203 取件”“取货码：123456”
  const code =
    first(
      /(?:取件码|取货码|提货码|取件号|开箱码)[为是：:\s]*([A-Za-z0-9]+(?:-[A-Za-z0-9]+)*)/,
      text,
    ) ?? first(/凭\s*([A-Za-z0-9]+(?:-[A-Za-z0-9]+)+|\d{4,8})\s*(?:取件|取货|领取)/, text);

  const signed = /(已签收|签收成功|已被.{0,8}签收|已取件|已取出)/.test(text);
  const arrived =
    code !== undefined ||
    /(已到达|已到|到达|已放入|已存入|放至|已投递至).{0,20}(驿站|快递柜|丰巢|代收点|自提点|服务站)/.test(
      text,
    );
  const delivering = /(派送中|正在派送|派件中|快递员.{0,6}(正在|将)|即将送达)/.test(text);

  if (!signed && !arrived && !delivering) return undefined;
  // 必须是快递语境
  if (!/(快递|包裹|驿站|快递柜|丰巢|运单|取件|派送|签收|菜鸟)/.test(text)) return undefined;

  const state: ParcelState = signed ? 'signed' : arrived ? 'arrived' : 'delivering';
  const station =
    first(
      /(?:到达|到|放入|存入|放至|投递至|已到达|至)\s*[【[]?([^，,。；;！!\]】]{2,30}?(?:驿站|快递柜|丰巢柜?|代收点|自提点|服务站|门卫|超市))/,
      text,
    ) ?? first(/[【[]([^\]】]{2,20}(?:驿站|丰巢|快递柜))[\]】]/, text);
  const carrier = CARRIERS.find((c) => text.includes(c));
  const tracking =
    first(/(?:运单号?|单号|快递单号|快件|包裹|运单)[：:\s]*([A-Za-z]{0,4}\d{8,20})/, text) ??
    first(/\b([A-Z]{2,4}\d{10,18})\b/, text);

  return { kind: 'parcel', fields: { state, code, station, carrier, tracking } };
}

// ---------------------------------------------------------------------------
// 账单 / 应还款
// ---------------------------------------------------------------------------

const BANKS = [
  '招商银行',
  '招行',
  '工商银行',
  '工行',
  '建设银行',
  '建行',
  '农业银行',
  '农行',
  '中国银行',
  '交通银行',
  '交行',
  '邮储银行',
  '浦发银行',
  '中信银行',
  '光大银行',
  '民生银行',
  '兴业银行',
  '平安银行',
  '广发银行',
  '华夏银行',
  '花呗',
  '白条',
  '借呗',
];

function findIssuer(text: string): string | undefined {
  const bracket = first(/^[【[]([^\]】]{2,12})[\]】]/, text);
  return BANKS.find((b) => text.includes(b)) ?? bracket;
}

function findCardTail(text: string): string | undefined {
  return first(/(?:尾号|末四位|尾数)[为是：:\s]*(\d{4})/, text) ?? first(/[（(](\d{4})[)）]/, text);
}

function extractBill(text: string, ctx: ExtractContext): Extraction | undefined {
  if (!/(账单|应还|还款日|最低还款|到期还款|待还|缴费|欠费)/.test(text)) return undefined;
  // 排除“还款成功”“已还清”——那是动账，不是待办账单
  if (/(还款成功|已还清|已还款|自动还款成功|缴费成功)/.test(text)) return undefined;

  const amountStr =
    first(
      /(?:本期|本月)?(?:应还|账单|应缴|欠费|待还)(?:金额|款)?(?:人民币|RMB)?[为是：:\s]*[¥￥]?\s*([\d,]+(?:\.\d{1,2})?)/,
      text,
    ) ?? first(/[¥￥]\s*([\d,]+(?:\.\d{1,2})?)/, text);
  const duePart = first(
    /(?:还款日|到期还款日|最后还款日|缴费截止日?|请于|截止)[为是：:\s]*([^，,。；;]{3,16})/,
    text,
  );
  const dueDate = duePart ? resolveDate(duePart, ctx.today) : undefined;
  const amount = amountStr ? parseAmount(amountStr) : undefined;
  if (amount === undefined && dueDate === undefined) return undefined;

  return {
    kind: 'bill',
    fields: { issuer: findIssuer(text), amount, dueDate, cardTail: findCardTail(text) },
  };
}

// ---------------------------------------------------------------------------
// 动账
// ---------------------------------------------------------------------------

function extractPayment(text: string): Extraction | undefined {
  const out = /(支出|消费|支付|扣款|扣费|转出|付款|还款成功|自动还款成功|缴费成功)/.test(text);
  const inn = /(收入|入账|转入|存入|退款|到账)/.test(text);
  if (!out && !inn) return undefined;
  if (!/(银行|账户|卡|余额|微信支付|支付宝|人民币|RMB|[¥￥]|元)/.test(text)) return undefined;

  const amountStr =
    first(
      /(?:支出|消费|支付|扣款|扣费|转出|付款|收入|入账|转入|存入|退款|到账|还款)(?:金额)?(?:人民币|RMB)?[为是：:\s]*[¥￥]?\s*([\d,]+(?:\.\d{1,2})?)\s*元?/,
      text,
    ) ??
    first(/(?:金额|交易金额)[为是：:\s]*(?:人民币|RMB)?[¥￥]?\s*([\d,]+(?:\.\d{1,2})?)/, text) ??
    first(/(?:人民币|RMB|[¥￥])\s*([\d,]+(?:\.\d{1,2})?)/, text);
  const amount = amountStr ? parseAmount(amountStr) : undefined;
  if (amount === undefined || amount <= 0) return undefined;

  const balanceStr = first(/余额(?:为|是)?[：:\s]*[¥￥]?\s*([\d,]+(?:\.\d{1,2})?)/, text);
  const merchant =
    first(/(?:在|于)\s*([^，,。；;\d]{2,24}?)\s*(?:消费|支付|付款)/, text) ??
    first(/(?:商户|对方|交易对方)[：:\s]*([^，,。；;]{2,24})/, text);

  return {
    kind: 'payment',
    fields: {
      direction: inn && !out ? 'in' : 'out',
      amount,
      merchant,
      cardTail: findCardTail(text),
      balance: balanceStr ? parseAmount(balanceStr) : undefined,
    },
  };
}

// ---------------------------------------------------------------------------
// 行程
// ---------------------------------------------------------------------------

function extractTrip(text: string, ctx: ExtractContext): Extraction | undefined {
  // 火车：12306 格式“10月8日G1234次 北京南08:10开，7车12F号”
  const train = /([GDCZTKYL]\d{1,4})\s*次/.exec(text);
  if (train && /(12306|铁路|车次|检票|开|座|号)/.test(text)) {
    const fields: TripFields = { mode: 'train', number: train[1] ?? '' };
    const date = resolveDate(text, ctx.today);
    const time = first(/([01]?\d|2[0-3])[:：](\d{2})\s*开/, text, 0);
    if (date && time) fields.departAt = `${date} ${resolveTime(time)}`;
    fields.from = first(/次\s*[，,]?\s*([\u4e00-\u9fa5]{2,8}?)站?\s*\d{1,2}[:：]\d{2}\s*开/, text);
    fields.to = first(/(?:开往|到达?|至)\s*([\u4e00-\u9fa5]{2,8}?站?)(?=[，,。\s]|$)/, text);
    fields.seat = first(/(\d{1,2}车\s*\d{1,3}[A-F]?号?)/, text);
    fields.gate = first(/检票口[：:\s]*([A-Za-z0-9]+)/, text);
    return { kind: 'trip', fields };
  }
  // 航班：“CA1234 航班”“航班号 MU5101”
  const flight = /(?:航班号?[：:\s]*)?\b([A-Z0-9]{2}\d{3,4})\b\s*(?:航班|次航班)?/.exec(text);
  if (flight && /(航班|起飞|登机|值机)/.test(text)) {
    const fields: TripFields = { mode: 'flight', number: flight[1] ?? '' };
    const date = resolveDate(text, ctx.today);
    const time = resolveTime(text);
    if (date && time) fields.departAt = `${date} ${time}`;
    fields.gate = first(/登机口[：:\s]*([A-Za-z0-9]+)/, text);
    fields.from = first(/([\u4e00-\u9fa5]{2,6})(?:—|-|至|飞往)/, text);
    fields.to = first(/(?:—|-|至|飞往)([\u4e00-\u9fa5]{2,6})/, text);
    return { kind: 'trip', fields };
  }
  return undefined;
}

// ---------------------------------------------------------------------------
// 预约
// ---------------------------------------------------------------------------

function extractAppointment(text: string, ctx: ExtractContext): Extraction | undefined {
  if (!/(预约成功|挂号成功|已预约|预约了|就诊时间|就诊日期|预约时间)/.test(text)) return undefined;
  const date = resolveDate(text, ctx.today);
  const time = resolveTime(text) ?? first(/(上午|下午|晚上)/, text);
  const clock =
    time === '上午' ? '09:00' : time === '下午' ? '14:00' : time === '晚上' ? '19:00' : time;
  return {
    kind: 'appointment',
    fields: {
      org:
        first(/[【[]([^\]】]{2,20})[\]】]/, text) ??
        first(/([\u4e00-\u9fa5]{2,16}(?:医院|诊所|银行|中心|大厅|政务))/, text),
      // 科室紧跟在分隔符（冒号、空格、逗号）之后，避免把“预约成功：儿科”整段当作科室名
      dept: first(/(?:^|[：:\s，,])([\u4e00-\u9fa5]{1,6}科)(?=[\s，,]|\d|$)/, text),
      at: date ? `${date} ${clock ?? '09:00'}` : undefined,
    },
  };
}

// ---------------------------------------------------------------------------
// 入口
// ---------------------------------------------------------------------------

/**
 * 按优先级依次尝试：验证码 > 行程 > 预约 > 快递 > 账单 > 动账。
 * 行程与预约的特征词最强，放在前面；账单排在动账之前，避免“账单金额”被当成消费。
 */
export function extract(text: string, ctx: ExtractContext): Extraction {
  const t = text.replace(/\s+/g, ' ').trim();
  if (isOtp(t)) return { kind: 'otp', fields: {} };
  return (
    extractTrip(t, ctx) ??
    extractAppointment(t, ctx) ??
    extractParcel(t) ??
    extractBill(t, ctx) ??
    extractPayment(t) ?? { kind: 'other', fields: {} }
  );
}
