import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { defineConfig } from 'tsup';

/**
 * 收集所有 workspace 包声明的第三方依赖，作为外部依赖（运行时从 node_modules 加载）。
 * workspace 包（@hearth/*）本身打进产物。原生模块 better-sqlite3 必须保持外部引用。
 */
function thirdPartyDeps(): string[] {
  const root = join(import.meta.dirname, '../..');
  const deps = new Set<string>();
  for (const group of ['packages', 'apps']) {
    for (const dir of readdirSync(join(root, group))) {
      // 非 Node 包（例如 apps/android）没有 package.json，跳过
      if (!existsSync(join(root, group, dir, 'package.json'))) continue;
      const pkg = JSON.parse(readFileSync(join(root, group, dir, 'package.json'), 'utf8')) as {
        dependencies?: Record<string, string>;
      };
      for (const name of Object.keys(pkg.dependencies ?? {})) {
        if (!name.startsWith('@hearth/')) deps.add(name);
      }
    }
  }
  return [...deps];
}

const external = thirdPartyDeps();

export default defineConfig({
  entry: ['src/main.ts'],
  format: ['esm'],
  target: 'node22',
  platform: 'node',
  outDir: 'dist',
  clean: true,
  sourcemap: true,
  noExternal: [/^@hearth\//],
  // 同时匹配子路径导入，例如 @modelcontextprotocol/sdk/server/mcp.js
  external: external.map(
    (name) => new RegExp(`^${name.replace(/[.*+?^${}()|[\]\\/]/g, '\\$&')}(/.*)?$`),
  ),
  banner: { js: '#!/usr/bin/env node' },
});
