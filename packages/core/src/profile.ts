import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { parse as parseYaml, stringify as stringifyYaml } from 'yaml';
import { HearthError } from './errors.js';

/*
 * 配置档（需求 1.1、22.4）：`config/profiles/<name>.yaml` 覆盖 `hearth.yaml` 的一小部分字段，
 * 让同一份程序在家里主机（home）和手机（phone）上以不同方式运行。
 *
 * 规则：
 * - 只能覆盖白名单内的字段；白名单之外的字段直接报错（避免档位悄悄改掉安全相关配置）；
 * - 对象深合并；数组与标量整体替换；`null` 表示把该字段恢复为默认（删除）；
 * - 不含密钥：只能出现 env:NAME 这样的引用（往返测试据此保证序列化安全）。
 */

/** 允许被档位覆盖的字段路径（前缀匹配：`engines.providers` 允许其下任意子键）。 */
export const PROFILE_ALLOWED: readonly string[] = [
  'server',
  'dataDir',
  'household.timezone',
  'engines.default',
  'engines.fallback',
  'engines.providers',
  'privacy.localOnly',
  'privacy.defaultUserSensitivity',
  'scheduler.intervalSeconds',
  'tasks',
  'review',
  'steward',
  'search',
  'mind',
  'backup',
  // 运行位置相关的新段
  'runtime',
  'replication',
  'cost',
  'autonomy',
];

export type ProfileName = 'home' | 'phone';

export function isPlainObject(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

/** 深合并：b 覆盖 a。对象递归，其余整体替换；b 中值为 null 的键会从结果中删除。 */
export function deepMerge<T extends Record<string, unknown>>(a: T, b: Record<string, unknown>): T {
  const out: Record<string, unknown> = { ...a };
  const removed = new Set<string>();
  for (const [k, v] of Object.entries(b)) {
    if (v === null) {
      removed.add(k);
    } else if (isPlainObject(v) && isPlainObject(out[k])) {
      out[k] = deepMerge(out[k] as Record<string, unknown>, v);
    } else if (isPlainObject(v)) {
      out[k] = deepMerge({}, v);
    } else {
      out[k] = v;
    }
  }
  if (removed.size === 0) return out as T;
  const kept: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(out)) if (!removed.has(k)) kept[k] = v;
  return kept as T;
}

/** 档位里出现的、不在白名单内的字段路径（叶子或整段）。 */
export function disallowedPaths(profile: Record<string, unknown>): string[] {
  const bad: string[] = [];
  const walk = (node: unknown, path: string): void => {
    const allowedExact = PROFILE_ALLOWED.includes(path);
    const underAllowed = PROFILE_ALLOWED.some((p) => path === p || path.startsWith(`${p}.`));
    if (underAllowed) return;
    const hasAllowedChild = PROFILE_ALLOWED.some((p) => p.startsWith(`${path}.`));
    if (isPlainObject(node) && hasAllowedChild) {
      for (const [k, v] of Object.entries(node)) walk(v, `${path}.${k}`);
      return;
    }
    if (!allowedExact) bad.push(path);
  };
  for (const [k, v] of Object.entries(profile)) walk(v, k);
  return bad;
}

/** 校验档位内容；有白名单之外的字段就抛错。 */
export function validateProfile(name: string, profile: unknown): Record<string, unknown> {
  if (profile === null || profile === undefined) return {};
  if (!isPlainObject(profile)) {
    throw new HearthError('profile_invalid', `配置档 ${name} 必须是一个对象`, 500);
  }
  const bad = disallowedPaths(profile);
  if (bad.length > 0) {
    throw new HearthError(
      'profile_invalid',
      `配置档 ${name} 含有不允许覆盖的字段：\n${bad.map((p) => `  - ${p}`).join('\n')}`,
      500,
    );
  }
  return profile;
}

/** 字面密钥检查：档位里的 apiKey / token / secret 一类字段只能是 env: / vault: 引用。 */
export function literalSecretPaths(profile: Record<string, unknown>): string[] {
  const hits: string[] = [];
  const walk = (node: unknown, path: string): void => {
    if (isPlainObject(node)) {
      for (const [k, v] of Object.entries(node)) walk(v, path ? `${path}.${k}` : k);
    } else if (typeof node === 'string' && /(^|\.)(api_?key|token|secret|password)$/i.test(path)) {
      if (!/^(env|vault):[A-Za-z_][A-Za-z0-9_]*$/.test(node)) hits.push(path);
    }
  };
  walk(profile, '');
  return hits;
}

/** 把档位应用到原始的 hearth.yaml 对象上（未校验的 raw，之后再交给 schema）。 */
export function applyProfile(
  base: Record<string, unknown>,
  name: string,
  profile: unknown,
): Record<string, unknown> {
  const checked = validateProfile(name, profile);
  const secrets = literalSecretPaths(checked);
  if (secrets.length > 0) {
    throw new HearthError(
      'profile_invalid',
      `配置档 ${name} 里不能写明文密钥，请改成 env:NAME：${secrets.join('、')}`,
      500,
    );
  }
  return deepMerge(base, checked);
}

/** 读取 `<configDir>/profiles/<name>.yaml`。文件不存在时抛错并提示可用的档位名。 */
export function readProfileFile(configDir: string, name: string): Record<string, unknown> {
  if (!/^[a-z][a-z0-9-]{0,30}$/.test(name)) {
    throw new HearthError('profile_invalid', `配置档名称不合法：${name}`, 400);
  }
  const path = resolve(configDir, 'profiles', `${name}.yaml`);
  let raw: string;
  try {
    raw = readFileSync(path, 'utf8');
  } catch (err) {
    throw new HearthError('profile_not_found', `找不到配置档：${path}`, 500, { cause: err });
  }
  return validateProfile(name, parseYaml(raw));
}

/** 序列化（往返测试用，也用于 `hearthd doctor` 打印生效配置，密钥引用保持原样）。 */
export function stringifyProfile(profile: Record<string, unknown>): string {
  return stringifyYaml(profile, { sortMapEntries: true });
}

export function parseProfile(text: string): Record<string, unknown> {
  const v = parseYaml(text) as unknown;
  return isPlainObject(v) ? v : {};
}
