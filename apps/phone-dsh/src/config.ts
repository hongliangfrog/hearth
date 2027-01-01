import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';

/**
 * 手机端 DeepSeek Harness 的配置（~/.hearth-phone/config.json，权限 600）。
 * 由安卓 App 的“手机上的 DeepSeek Harness”页面生成一条安装命令写入，也可以手动编辑。
 */
export interface PhoneConfig {
  /** 家里 Hearth 的地址（Tailscale 等），例如 https://hearth.xxx.ts.net */
  hearthUrl: string;
  /** App 通过 /api/v1/agent/engine-token 签发的 MCP 令牌（作用域 mcp + device） */
  hearthToken: string;
  /** dsh initialize 的模型路由 */
  provider: string;
  model: string;
  /** 云端 API Key 所在的环境变量名 → 值（例如 DEEPSEEK_API_KEY） */
  apiKeys: Record<string, string>;
  /** App 与本桥之间的配对密钥；首次启动自动生成 */
  bridgeSecret: string;
  port: number;
  /** dsh 可执行文件 */
  dshCommand: string;
}

export const DEFAULT_DIR = join(process.env['HOME'] ?? '.', '.hearth-phone');

export function loadPhoneConfig(path = join(DEFAULT_DIR, 'config.json')): {
  config: PhoneConfig;
  path: string;
  created: boolean;
} {
  const defaults: PhoneConfig = {
    hearthUrl: '',
    hearthToken: '',
    provider: 'deepseek-official',
    model: 'deepseek-v4-flash',
    apiKeys: {},
    bridgeSecret: randomBytes(24).toString('base64url'),
    port: 8765,
    dshCommand: 'dsh',
  };
  let created = false;
  let config = defaults;
  if (existsSync(path)) {
    config = { ...defaults, ...(JSON.parse(readFileSync(path, 'utf8')) as Partial<PhoneConfig>) };
  } else {
    created = true;
  }
  // 首次启动或旧配置缺少密钥时写回，保证密钥稳定
  if (created || !config.bridgeSecret) {
    mkdirSync(dirname(path), { recursive: true, mode: 0o700 });
    writeFileSync(path, JSON.stringify(config, null, 2), { mode: 0o600 });
  }
  return { config, path, created };
}
