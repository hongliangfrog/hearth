/*
 * 决策量化的确定性函数（EVOLUTION_DESIGN §4.6）。模型不心算：决策卡里的数字都由这里算出。
 * 金额单位：元；利率为年利率小数（0.042 = 4.2%）。结果四舍五入到分。
 */
const r2 = (x: number): number => Math.round(x * 100) / 100;

/** 等额本息月供。 */
export function monthlyPayment(principal: number, annualRate: number, months: number): number {
  if (months <= 0) return principal;
  const i = annualRate / 12;
  if (i === 0) return r2(principal / months);
  const f = Math.pow(1 + i, months);
  return r2((principal * i * f) / (f - 1));
}

/** 等额本息下，剩余本金 principal、剩余 months 个月的总利息。 */
export function totalInterest(principal: number, annualRate: number, months: number): number {
  return r2(monthlyPayment(principal, annualRate, months) * months - principal);
}

/** 剩余本金在还完 k 期后的余额。 */
export function balanceAfter(principal: number, annualRate: number, months: number, k: number): number {
  const i = annualRate / 12;
  const pay = monthlyPayment(principal, annualRate, months);
  if (i === 0) return r2(principal - pay * k);
  return r2(principal * Math.pow(1 + i, k) - pay * ((Math.pow(1 + i, k) - 1) / i));
}

export interface PrepayResult {
  /** 不提前还的总利息 */
  baselineInterest: number;
  /** 提前还后的总利息（含已还部分之外的剩余） */
  newInterest: number;
  interestSaved: number;
  newMonthly: number;
  newMonths: number;
  /** 提前还款后每月现金流变化（正数 = 月供下降） */
  monthlyChange: number;
}

/**
 * 提前还贷：prepay 为一次性提前还的本金。
 * - shorten：月供不变，缩短年限；
 * - reduce：年限不变，减少月供。
 */
export function loanPrepay(p: {
  principal: number;
  annualRate: number;
  monthsLeft: number;
  prepay: number;
  mode: 'shorten' | 'reduce';
}): PrepayResult {
  const { principal, annualRate, monthsLeft, mode } = p;
  const prepay = Math.min(Math.max(p.prepay, 0), principal);
  const basePay = monthlyPayment(principal, annualRate, monthsLeft);
  const baselineInterest = totalInterest(principal, annualRate, monthsLeft);
  const remain = principal - prepay;
  const i = annualRate / 12;
  if (remain <= 0) {
    return {
      baselineInterest,
      newInterest: 0,
      interestSaved: baselineInterest,
      newMonthly: 0,
      newMonths: 0,
      monthlyChange: basePay,
    };
  }
  if (mode === 'reduce') {
    const newMonthly = monthlyPayment(remain, annualRate, monthsLeft);
    const newInterest = totalInterest(remain, annualRate, monthsLeft);
    return {
      baselineInterest,
      newInterest,
      interestSaved: r2(baselineInterest - newInterest),
      newMonthly,
      newMonths: monthsLeft,
      monthlyChange: r2(basePay - newMonthly),
    };
  }
  // shorten：月供 basePay 不变，求新期数 n：remain = pay × (1 - (1+i)^-n) / i
  let n: number;
  if (i === 0) n = Math.ceil(remain / basePay);
  else {
    const x = 1 - (remain * i) / basePay;
    n = x <= 0 ? monthsLeft : Math.ceil(-Math.log(x) / Math.log(1 + i));
  }
  n = Math.max(1, Math.min(n, monthsLeft));
  const newInterest = r2(basePay * n - remain);
  return {
    baselineInterest,
    newInterest: Math.max(0, newInterest),
    interestSaved: r2(baselineInterest - Math.max(0, newInterest)),
    newMonthly: basePay,
    newMonths: n,
    monthlyChange: 0,
  };
}

/** 分期的实际年化（IRR 近似，二分法）。price 一次付清的价格；periods 期数；perPeriod 每期付款。 */
export function installmentApr(price: number, periods: number, perPeriod: number): number {
  if (periods <= 0 || perPeriod * periods <= price) return 0;
  let lo = 0;
  let hi = 1; // 月利率上限 100%
  for (let k = 0; k < 80; k++) {
    const mid = (lo + hi) / 2;
    const pv = mid === 0 ? perPeriod * periods : (perPeriod * (1 - Math.pow(1 + mid, -periods))) / mid;
    if (pv > price) lo = mid;
    else hi = mid;
  }
  return Math.round(((lo + hi) / 2) * 12 * 10000) / 10000;
}

/** 总成本比较：返回按总成本升序的 id 列表与各自总成本。 */
export function compareTotal(options: Array<{ id: string; total: number }>): Array<{ id: string; total: number; rank: number }> {
  return [...options]
    .sort((a, b) => a.total - b.total)
    .map((o, i) => ({ id: o.id, total: r2(o.total), rank: i + 1 }));
}
