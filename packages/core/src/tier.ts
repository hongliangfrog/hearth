/*
 * 端侧分级的 TS 版（EVOLUTION_DESIGN §4.2）。规则与 contracts/signals/tier-rules.json 一致，
 * 服务端用它做 P0 兜底；Android 端 TierClassifier.kt 是同一套规则的 Kotlin 实现，二者有对拍单测。
 */
export const TIER_RULES = {
  version: 1,
  p0Patterns: ['验证码', '校验码', '动态码', '动态密码', '登录密码', '支付密码'],
  p0Regex: ['(?<![\\d])\\d{15,19}(?![\\d])', '(?<![\\d])\\d{17}[\\dXx](?![\\d])'],
  chatPackages: ['com.tencent.mm', 'com.tencent.wework', 'com.alibaba.android.rimet', 'com.tencent.mobileqq'],
  maskRegex: [{ re: '(?<![\\d])(\\d{4})\\d{7,11}(\\d{4})(?![\\d])', to: '$1****$2' }],
} as const;

export type Tier = 'P0' | 'P1' | 'P2';

const p0Res = TIER_RULES.p0Regex.map((r) => new RegExp(r));
const maskRes = TIER_RULES.maskRegex.map((m) => ({ re: new RegExp(m.re, 'g'), to: m.to }));

/** 命中 P0（绝不应出现在服务端）。 */
export function isP0(text: string): boolean {
  if (TIER_RULES.p0Patterns.some((p) => text.includes(p))) return true;
  return p0Res.some((re) => re.test(text));
}

/** 长数字打码，保留首尾 4 位。 */
export function maskNumbers(text: string): string {
  let out = text;
  for (const m of maskRes) out = out.replace(m.re, m.to);
  return out;
}

export function isChatPackage(pkg: string): boolean {
  return (TIER_RULES.chatPackages as readonly string[]).includes(pkg);
}
