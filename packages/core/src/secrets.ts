import { statSync } from 'node:fs';
import { HearthError } from './errors.js';

/**
 * 解析密钥引用。配置文件中只写引用名，不写密钥本身。
 *
 * 支持的格式：
 * - `env:NAME`：读取环境变量 NAME（P0 默认方式，配合 .env 或 systemd EnvironmentFile）
 *
 * 预留：`vault:NAME`（P2 引入加密保险库后实现）。
 */
export function resolveSecret(ref: string | undefined): string | undefined {
  if (ref === undefined || ref === '') return undefined;

  const sep = ref.indexOf(':');
  if (sep <= 0) {
    throw new HearthError('invalid_secret_ref', `密钥引用格式错误：${ref}（应为 env:NAME）`, 500);
  }
  const scheme = ref.slice(0, sep);
  const name = ref.slice(sep + 1);

  switch (scheme) {
    case 'env': {
      const value = process.env[name];
      return value === undefined || value === '' ? undefined : value;
    }
    case 'vault':
      throw new HearthError('vault_not_available', `保险库尚未启用，请先改用 env:${name}`, 500);
    default:
      throw new HearthError('invalid_secret_ref', `不支持的密钥引用类型：${scheme}`, 500);
  }
}

/** 解析必填密钥，缺失时报错并提示需要设置的变量。 */
export function requireSecret(ref: string, purpose: string): string {
  const value = resolveSecret(ref);
  if (value === undefined) {
    throw new HearthError('secret_missing', `缺少${purpose}：请设置 ${ref}`, 500);
  }
  return value;
}

/**
 * 密钥文件的权限有没有问题（纯函数，给单测用）。
 * 只问一件事：除所有者以外还有人能读吗。`mode` 传 `statSync(p).mode`。
 * 只看低 9 位权限，setuid 一类特殊位不在这一项里（那个由属主与部署规则管）。
 */
export function secretFileProblem(mode: number): string | null {
  const perm = mode & 0o777;
  // 补零到四位：0o640 打成 “640” 容易看错行，特殊位那一列补 0 后就是运维熟悉的写法。
  if ((perm & 0o077) !== 0)
    return `权限是 ${perm.toString(8).padStart(4, '0')}，同组或其他用户可读（应为 0600）`;
  return null;
}

/**
 * 检查密钥文件的权限，有问题返回一句描述，没问题返回 undefined。
 * 读不到文件属性也算问题：存着全家令牌签名密钥的路径，不该是统计不了的。
 * 这里不抛：家里主机的部署方式多（systemd EnvironmentFile 常常是 0640），
 * 警告还是拒启动由调用方按运行位置定（apps/hearthd 的 openRuntime）。
 */
export function inspectSecretFile(path: string): string | undefined {
  try {
    return secretFileProblem(statSync(path).mode) ?? undefined;
  } catch (e) {
    return `读不到文件属性：${e instanceof Error ? e.message : String(e)}`;
  }
}
