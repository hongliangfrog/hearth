#!/usr/bin/env node
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { parseArgs } from 'node:util';
import { createLogger } from '@hearth/core';
import { DshEngine } from '@hearth/engine';
import { startBridge } from './bridge.js';
import { DEFAULT_DIR, loadPhoneConfig } from './config.js';

/*
 * 启动：hearth-phone-dsh（在 Termux 中）。
 * 1. 读取 ~/.hearth-phone/config.json（首次运行生成配对密钥）；
 * 2. 以子进程启动 dsh --profile sdk，overlay 接入家里的 Hearth MCP；
 * 3. 在 127.0.0.1:<port> 提供 /health、/turn 给安卓 App。
 */

// hearth-phone-dsh setup --hearth <url> --token <hth_…> [--deepseek-key <sk-…>] [--model <m>] [--provider <p>]
if (process.argv[2] === 'setup') {
  const { values } = parseArgs({
    args: process.argv.slice(3),
    options: {
      hearth: { type: 'string' },
      token: { type: 'string' },
      'deepseek-key': { type: 'string' },
      provider: { type: 'string' },
      model: { type: 'string' },
      port: { type: 'string' },
    },
  });
  const current = loadPhoneConfig();
  const next = {
    ...current.config,
    ...(values.hearth ? { hearthUrl: values.hearth.replace(/\/+$/, '') } : {}),
    ...(values.token ? { hearthToken: values.token } : {}),
    ...(values.provider ? { provider: values.provider } : {}),
    ...(values.model ? { model: values.model } : {}),
    ...(values.port ? { port: Number(values.port) } : {}),
    apiKeys: {
      ...current.config.apiKeys,
      ...(values['deepseek-key'] && !values['deepseek-key'].startsWith('<')
        ? { DEEPSEEK_API_KEY: values['deepseek-key'] }
        : {}),
    },
  };
  writeFileSync(current.path, JSON.stringify(next, null, 2), { mode: 0o600 });
  console.log(`已写入 ${current.path}\n运行 hearth-phone-dsh 启动；配对密钥：${next.bridgeSecret}`);
  process.exit(0);
}

const { config, path, created } = loadPhoneConfig();
const logger = createLogger({ destination: 2 });

if (!config.hearthUrl || !config.hearthToken) {
  console.error(
    [
      created ? `已生成配置：${path}` : `配置不完整：${path}`,
      '请在 Hearth App 的“设置 → 手机上的 DeepSeek Harness”复制安装命令执行，',
      '或手动填写 hearthUrl、hearthToken、apiKeys。',
      '',
      `配对密钥（粘贴到 App 中）：${config.bridgeSecret}`,
    ].join('\n'),
  );
  process.exit(1);
}

const workDir = join(DEFAULT_DIR, 'workspace');
mkdirSync(workDir, { recursive: true });
const patch = join(import.meta.dirname, '..', 'hearth-phone.patch.yml');

const engine = new DshEngine({
  id: 'phone-dsh',
  command: config.dshCommand,
  profile: 'sdk',
  args: ['--patch', patch],
  cwd: workDir,
  home: join(DEFAULT_DIR, 'dsh-home'),
  provider: config.provider,
  model: config.model,
  env: {
    ...config.apiKeys,
    HEARTH_BASE_URL: config.hearthUrl.replace(/\/+$/, ''),
    HEARTH_ENGINE_TOKEN: config.hearthToken,
  },
  timeoutMs: 10 * 60_000,
  logger,
  hearthMcpUrl: `${config.hearthUrl}/mcp`,
});

/** 家里 Hearth 的情境快照；家里连不上时返回 undefined（dsh 仍可对话，只是看不到家里的数据）。 */
async function context(input: string): Promise<string | undefined> {
  const url = new URL('/api/v1/agent/context', config.hearthUrl);
  url.searchParams.set('q', input.slice(0, 500));
  const res = await fetch(url, {
    headers: { authorization: `Bearer ${config.hearthToken}` },
    signal: AbortSignal.timeout(3000),
  });
  if (!res.ok) return undefined;
  const body = (await res.json()) as { text?: string };
  return body.text || undefined;
}

const server = await startBridge({
  engine,
  secret: config.bridgeSecret,
  port: config.port,
  context,
  log: (m) => logger.warn(m),
});
console.error(
  `DeepSeek Harness 已在手机上就绪：http://127.0.0.1:${config.port}（模型 ${config.provider}/${config.model}）`,
);
console.error(`配对密钥：${config.bridgeSecret}`);

const stop = () => {
  engine.stop();
  server.close(() => process.exit(0));
};
process.on('SIGINT', stop);
process.on('SIGTERM', stop);
