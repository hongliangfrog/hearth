import { readFileSync } from 'node:fs';
import { join } from 'node:path';

/**
 * 版本号（docs/R05_PLAN.md W12.2：`hearth-phone status` 与 `/healthz` 都要报一个版本）。
 *
 * 从包里的 package.json / VERSION 读，不在代码里写死——写死的版本号迟早和包里的不一致，
 * 而诊断页上「哪个版本在跑」错一次，之后所有排查都白做。
 */

/** 从 package.json 文本里取版本号（纯函数，单测直接喂字符串）。 */
export function parseVersion(jsonText: string): string | undefined {
  try {
    const v = (JSON.parse(jsonText) as { version?: unknown }).version;
    return typeof v === 'string' && v.trim() !== '' ? v.trim() : undefined;
  } catch {
    return undefined;
  }
}

/**
 * 从 VERSION 文件文本取版本号（纯函数）。
 * 手机上的发布包只有 `hearth-phone/VERSION` 这一行，没有 package.json（打包时
 * 刻意改名成 package.info.json，免得一份多余的 package.json 干扰 Node 的模块解析）。
 * 取首行：脚本写成一行，但手改的人可能加注释或空行。
 */
export function parseVersionText(text: string): string | undefined {
  const v = text.split('\n')[0]?.trim();
  return v !== undefined && v !== '' ? v : undefined;
}

let cached: string | undefined;

/**
 * 当前运行的 Hearth 版本；读不到就返回 'unknown'。
 * 不抛异常：健康检查不该因为读不到版本而挂掉，报 unknown 比报 500 诚实。
 *
 * 候选路径按三种情形排：
 * - tsx 跑源码（packages/core/src/version.ts）→ ../package.json 是 packages/core/package.json；
 * - tsup 打出来的 apps/hearthd/dist/main.js → ../package.json 就是 apps/hearthd/package.json；
 * - 手机上跑发布包（hearth-phone/dist/main.js）→ 上层只有 VERSION，没有 package.json。
 *   必须和 `scripts/phone/hearth-phone status` 读同一个 VERSION：两边各读各的，
 *   就会出现「App 里两个地方显示不同版本」这种最难查的不一致。
 */
export function hearthVersion(): string {
  if (cached !== undefined) return cached;
  const here = import.meta.dirname;
  for (const rel of ['../package.json', '../../package.json', '../../../package.json']) {
    try {
      const v = parseVersion(readFileSync(join(here, rel), 'utf8'));
      if (v !== undefined) {
        cached = v;
        return v;
      }
    } catch {
      // 这个候选不存在，换下一个
    }
  }
  for (const rel of ['../VERSION', '../../VERSION']) {
    try {
      const v = parseVersionText(readFileSync(join(here, rel), 'utf8'));
      if (v !== undefined) {
        cached = v;
        return v;
      }
    } catch {
      // 同上
    }
  }
  return 'unknown';
}
