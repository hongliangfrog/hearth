import { RULES } from './rules.js';
import type { DetectionRule } from './rules.js';

/**
 * 契约 X4 的单段文本操作（与手机 PrivacyGuard.kt、ai_faminy_llm hearth_rules.py 同义，cases.json 对拍）。
 *
 * - classifyText：敏感级别 + 命中规则（按规则顺序去重）
 * - scrubSecrets：只打码 secret 级（所有出口都要做）
 * - maskForCloud：scrubSecrets 之后按 egress.cloud = mask 打码（决策 D3：手机号留尾 4 位、地址留到街道），
 *   记号写进 CloudMask，模型回答 / 工具参数里的记号用 unmask 换回原文
 */
export type TextLevel = 'public' | 'private' | 'secret';

const hits = (rule: DetectionRule, text: string): boolean => {
  for (const m of text.matchAll(new RegExp(rule.pattern.source, rule.pattern.flags))) {
    if (!rule.validate || rule.validate(m[0])) return true;
  }
  return false;
};

export function classifyText(text: string, rules: readonly DetectionRule[] = RULES): { level: TextLevel; hits: string[] } {
  const ids = rules.filter((r) => hits(r, text)).map((r) => r.id);
  const level: TextLevel = rules.some((r) => r.level === 'secret' && ids.includes(r.id))
    ? 'secret'
    : ids.length > 0
      ? 'private'
      : 'public';
  return { level, hits: ids };
}

export function scrubSecrets(text: string, rules: readonly DetectionRule[] = RULES): string {
  let out = text;
  for (const rule of rules) {
    if (rule.level !== 'secret' || !rule.mask) continue;
    const mask = rule.mask;
    out = out.replace(new RegExp(rule.pattern.source, rule.pattern.flags), (m) =>
      rule.validate && !rule.validate(m) ? m : mask(m),
    );
  }
  return out;
}

/** 一次请求内的出云记号表：同一原文同一记号，后 4 位相同的不同号码依次加 #2、#3。 */
export class CloudMask {
  private readonly tokens = new Map<string, string>();
  private readonly counts = new Map<string, number>();

  token(label: string, original: string): string {
    for (const [t, o] of this.tokens) if (o === original && t.startsWith(`[${label}`)) return t;
    const n = (this.counts.get(label) ?? 0) + 1;
    this.counts.set(label, n);
    const t = n === 1 ? `[${label}]` : `[${label}#${n}]`;
    this.tokens.set(t, original);
    return t;
  }

  get size(): number {
    return this.tokens.size;
  }

  unmask(text: string): string {
    if (this.tokens.size === 0 || !text.includes('[')) return text;
    let out = text;
    for (const t of [...this.tokens.keys()].sort((a, b) => b.length - a.length)) out = out.split(t).join(this.tokens.get(t) ?? t);
    return out;
  }
}

export function maskForCloud(text: string, cm: CloudMask = new CloudMask(), rules: readonly DetectionRule[] = RULES): string {
  let out = scrubSecrets(text, rules);
  for (const rule of rules) {
    if (rule.level === 'secret' || rule.egress.cloud !== 'mask') continue;
    if (rule.cloudMask === 'mobile_tail4') {
      out = out.replace(new RegExp(rule.pattern.source, rule.pattern.flags), (m) => cm.token(`手机尾号${m.slice(-4)}`, m));
    } else if (rule.cloudMask === 'address_street') {
      const p = rule.cloudPattern ?? rule.pattern;
      out = out.replace(new RegExp(p.source, p.flags), (_m, keep: string, door: string) => keep + cm.token('门牌已隐藏', door));
    }
  }
  return out;
}
