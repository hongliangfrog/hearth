/*
 * 导出契约：pnpm contracts
 *   contracts/tools/tools.json                 工具清单（@hearth/mcp-server 的 TOOLS）
 *   contracts/cards/card.schema.json           卡片结构（packages/core/src/card.ts 的 zod schema）
 *   packages/core/src/sanitize-rules.gen.ts     净化规则（源是 contracts/cards/sanitize-rules.json）
 * CI 用 `pnpm contracts --check` 比对，任何一份不一致都非零退出。
 * 三份产物都不手写；`contracts/cards/examples/*.json` 与 sanitize-rules.json 是手写源头，不在这里生成。
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import * as prettier from 'prettier';
import { adviceJsonSchema, cardJsonSchema, factsJsonSchema, toJsonSchema, visionJsonSchema } from '@hearth/gateway';
import { TOOLS, stringifyToolContracts } from '@hearth/mcp-server';

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '..');

/** 净化规则的源头 JSON（Android 也直接读它，服务端读生成的 .gen.ts）。 */
const sanitizeRulesFile = resolve(root, 'contracts', 'cards', 'sanitize-rules.json');
const sanitizeRulesJson = readFileSync(sanitizeRulesFile, 'utf8');
const sanitizeRules = JSON.parse(sanitizeRulesJson) as Record<string, unknown>;

/**
 * 由 JSON 生成 core 里的常量模块。用 prettier 走一遍，保证产物本身格式稳定
 * （否则 `pnpm format:check` 会挑这个自动生成文件的错，而它又不该手改）。
 */
async function sanitizeRulesModule(): Promise<string> {
  const file = resolve(root, 'packages', 'core', 'src', 'sanitize-rules.gen.ts');
  const source =
    '// 由 scripts/gen-contracts.ts 从 contracts/cards/sanitize-rules.json 生成，请勿手改。\n' +
    '// 运行时不跨包读 JSON（打包后路径会变）；改规则请改那份 JSON 再跑 `pnpm contracts`。\n' +
    `export const SANITIZE_RULES = ${JSON.stringify(sanitizeRules, null, 2)} as const;\n`;
  const options = await prettier.resolveConfig(file);
  return prettier.format(source, { ...options, parser: 'typescript', filepath: file });
}

/** 待写出的契约：路径 → 内容。顺序固定，保证 diff 稳定。 */
const targets: Array<{ file: string; text: string; label: string }> = [
  {
    file: resolve(root, 'contracts', 'tools', 'tools.json'),
    text: stringifyToolContracts(TOOLS, toJsonSchema),
    label: `${TOOLS.length} 个工具`,
  },
  {
    file: resolve(root, 'contracts', 'cards', 'card.schema.json'),
    text: JSON.stringify(cardJsonSchema(), null, 2) + '\n',
    label: '卡片 schema',
  },
  {
    file: resolve(root, 'contracts', 'advice', 'advice.schema.json'),
    text: JSON.stringify(adviceJsonSchema(), null, 2) + '\n',
    label: '建议 schema',
  },
  {
    file: resolve(root, 'contracts', 'facts', 'facts.schema.json'),
    text: JSON.stringify(factsJsonSchema(), null, 2) + '\n',
    label: '事实层 schema（6 类）',
  },
  {
    file: resolve(root, 'contracts', 'vision', 'vision.schema.json'),
    text: JSON.stringify(visionJsonSchema(), null, 2) + '\n',
    label: '看图抽取 schema（8 类）',
  },
  {
    file: resolve(root, 'packages', 'core', 'src', 'sanitize-rules.gen.ts'),
    text: await sanitizeRulesModule(),
    label: `${(sanitizeRules['idPrefixes'] as unknown[]).length} 个 ID 前缀`,
  },
];

/** 读盘上的旧内容；不存在就当空串（一定判为过期）。 */
const onDisk = (file: string): string => (existsSync(file) ? readFileSync(file, 'utf8') : '');

if (process.argv.includes('--check')) {
  const stale = targets.filter(({ file, text }) => onDisk(file) !== text);
  if (stale.length > 0) {
    for (const { file } of stale)
      console.error(`${relative(root, file)} 已过期，请运行 pnpm contracts`);
    process.exit(1);
  }
  for (const { file, label } of targets)
    console.log(`${relative(root, file)} 是最新的（${label}）`);
} else {
  for (const { file, text, label } of targets) {
    mkdirSync(dirname(file), { recursive: true });
    writeFileSync(file, text);
    console.log(`已写入 ${relative(root, file)}（${label}）`);
  }
}
