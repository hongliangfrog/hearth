import type { Sensitivity } from '@hearth/core';

/**
 * 敏感信息检测规则。
 * 契约 X4：唯一源头是工作区 contracts/privacy/rules.json（v2），副本在 ai_app/contracts/privacy/。
 * 手机 PrivacyGuard.kt、ai_faminy_llm hearth_rules.py 各自实现，三边用 cases.json 对拍（test/parity.test.ts）。
 */
export interface DetectionRule {
  id: string;
  level: Exclude<Sensitivity, 'public'>;
  description: string;
  pattern: RegExp;
  /** 额外校验（例如身份证校验位、银行卡 Luhn 校验），用于降低误报 */
  validate?: (match: string) => boolean;
  /** secret 级内容的打码方式 */
  mask?: (match: string) => string;
  /** 出口策略（契约 X4 v2）：pass 原样、mask 打码、block 拒发 */
  egress: { home: 'pass' | 'mask' | 'block'; cloud: 'pass' | 'mask' | 'block' };
  /** egress.cloud = mask 时的打码方式（决策 D3） */
  cloudMask?: 'mobile_tail4' | 'address_street';
  /** address_street：第 1 组保留（到路/街/小区），第 2 组（门牌）隐藏 */
  cloudPattern?: RegExp;
}

/** 中国居民身份证校验位（GB 11643-1999）。 */
export function isValidCnId(id: string): boolean {
  if (!/^\d{17}[\dXx]$/.test(id)) return false;
  const weights = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2];
  const checks = '10X98765432';
  let sum = 0;
  for (let i = 0; i < 17; i++) sum += Number(id[i]) * (weights[i] ?? 0);
  return checks[sum % 11] === id[17]?.toUpperCase();
}

/** Luhn 校验（银行卡号）。 */
export function isValidLuhn(digits: string): boolean {
  const s = digits.replace(/\D/g, '');
  if (s.length < 13 || s.length > 19) return false;
  let sum = 0;
  let double = false;
  for (let i = s.length - 1; i >= 0; i--) {
    let d = Number(s[i]);
    if (double) {
      d *= 2;
      if (d > 9) d -= 9;
    }
    sum += d;
    double = !double;
  }
  return sum % 10 === 0;
}

const keepEdges = (value: string, head: number, tail: number): string => {
  const chars = [...value];
  if (chars.length <= head + tail) return '*'.repeat(chars.length);
  return (
    chars.slice(0, head).join('') +
    '*'.repeat(chars.length - head - tail) +
    chars.slice(-tail).join('')
  );
};

export const RULES: readonly DetectionRule[] = [
  // ---- secret：模型不可见，打码（顺序与手机 PrivacyGuard 相同：先整段密钥，再赋值，再证件卡号）----
  {
    id: 'private_key_block',
    level: 'secret',
    description: '私钥',
    pattern: /-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----/g,
    egress: { home: 'mask', cloud: 'mask' },
    mask: () => '[私钥已隐藏]',
  },
  {
    id: 'api_key_like',
    level: 'secret',
    description: '常见 API Key 格式',
    pattern: /(?<![A-Za-z0-9_])(?:sk-[A-Za-z0-9_-]{20,}|hth_[A-Za-z0-9_-]{20,}|ghp_[A-Za-z0-9]{30,}|AKIA[0-9A-Z]{16})(?![A-Za-z0-9_])/g,
    egress: { home: 'mask', cloud: 'mask' },
    mask: () => '[密钥已隐藏]',
  },
  {
    id: 'credential_assignment',
    level: 'secret',
    description: '密码、口令、验证码、密钥等赋值',
    pattern: /(?:密码|口令|支付密码|验证码|pin码|PIN|password|passwd|pwd|secret|api[_-]?key|token)\s*[:：=是为]\s*\S{3,}/gi,
    egress: { home: 'mask', cloud: 'mask' },
    mask: (m) => m.replace(/([:：=是为]\s*)\S+$/u, '$1[已隐藏]'),
  },
  {
    id: 'cn_id_card',
    level: 'secret',
    description: '中国居民身份证号',
    pattern: /(?<![0-9A-Za-z])[0-9]{17}[0-9Xx](?![0-9A-Za-z])/g,
    egress: { home: 'mask', cloud: 'mask' },
    validate: isValidCnId,
    mask: (m) => keepEdges(m, 3, 2),
  },
  {
    id: 'bank_card',
    level: 'secret',
    description: '银行卡号',
    pattern: /(?<![0-9])(?:[0-9][ -]?){15,18}[0-9](?![0-9])/g,
    egress: { home: 'mask', cloud: 'mask' },
    validate: isValidLuhn,
    mask: (m) => keepEdges(m.replace(/[ -]/g, ''), 0, 4),
  },

  // ---- private：只允许 home / device 信任区；出云时按 egress.cloud 处理（maskForCloud）----
  {
    id: 'cn_mobile',
    level: 'private',
    description: '中国大陆手机号',
    pattern: /(?<![0-9])(?:\+?86[ -]?)?1[3-9][0-9]{9}(?![0-9])/g,
    cloudMask: 'mobile_tail4',
    egress: { home: 'pass', cloud: 'mask' },
  },
  {
    id: 'email',
    level: 'private',
    description: '电子邮箱',
    pattern: /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g,
    egress: { home: 'pass', cloud: 'pass' },
  },
  {
    id: 'cn_plate',
    level: 'private',
    description: '车牌号',
    pattern: /[京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼][A-HJ-NP-Z][A-HJ-NP-Z0-9]{4,5}[A-HJ-NP-Z0-9挂学警港澳]/g,
    egress: { home: 'pass', cloud: 'pass' },
  },
  {
    id: 'address',
    level: 'private',
    description: '详细地址（含门牌、楼栋、单元、室）',
    pattern: /[\u4e00-\u9fa5]{2,}(?:路|街|道|巷|弄|小区|花园|公寓)[\u4e00-\u9fa50-9]*?[0-9]+(?:号|栋|幢|单元|室|楼)/g,
    cloudPattern: /([\u4e00-\u9fa5]{2,}(?:路|街|道|巷|弄|小区|花园|公寓))([0-9]+[A-Za-z]?(?:号院|号楼|号|栋|幢|座|单元|室|楼|层|期|弄)(?:-?[0-9]+[A-Za-z]?(?:号院|号楼|号|栋|幢|座|单元|室|楼|层|期|弄)?)*)/g,
    cloudMask: 'address_street',
    egress: { home: 'pass', cloud: 'mask' },
  },
  {
    id: 'personal_keywords',
    level: 'private',
    description: '涉及个人和家庭事务的关键词',
    pattern: /(?:我|我的|我们|我家|家里|老婆|老公|妻子|丈夫|儿子|女儿|孩子|父亲|母亲|爸爸|妈妈|爸|妈|岳父|岳母|公公|婆婆|爷爷|奶奶|外公|外婆)[^。！？\n]{0,20}?(?:病|诊断|体检|血压|血糖|用药|药|过敏|怀孕|医院|工资|收入|存款|贷款|房贷|车贷|负债|欠款|余额|理财|保单|保险|账户|户口|住址|地址|身份证|护照|学校|班级|成绩|密码)/g,
    egress: { home: 'pass', cloud: 'pass' },
  },
];
