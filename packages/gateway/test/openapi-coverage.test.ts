import { readdirSync, readFileSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

/*
 * OpenAPI 覆盖对拍（C2）：防止「代码加了路由但契约没跟上」再次漂移。
 *
 * 做法是纯静态的：扫 packages/gateway/src 里所有 `app.<method>('<literal path>'` 注册，
 * 归一化路径参数（`:id` 与 `{id}` 都当作 `{x}`），再和 contracts/openapi/hearth-v1.yaml 里
 * 声明的 (method, path) 逐条比对。代码里出现、文档里缺的，测试就红并列出清单。
 *
 * 不引第三方 yaml 解析器：只按「两空格缩进的路径、四空格缩进的方法」这种固定版式抽取，
 * 与仓库现有 openapi 的书写风格一致，够用且对 CI 无额外依赖。
 */

const METHODS = ['get', 'post', 'put', 'patch', 'delete'] as const;
const SRC_DIR = resolve(import.meta.dirname, '../src');
const SPEC_PATH = resolve(import.meta.dirname, '../../../contracts/openapi/hearth-v1.yaml');

/** `:foo` / `{foo}` 统一成 `{x}`，让代码与文档的路径参数写法可对齐比较。 */
function normalize(path: string): string {
  return path.replace(/:[A-Za-z0-9_]+/g, '{x}').replace(/\{[^}]+\}/g, '{x}');
}

function walkTs(dir: string): string[] {
  const out: string[] = [];
  for (const name of readdirSync(dir)) {
    const p = join(dir, name);
    if (statSync(p).isDirectory()) out.push(...walkTs(p));
    else if (name.endsWith('.ts')) out.push(p);
  }
  return out;
}

function codeOperations(): Set<string> {
  const ops = new Set<string>();
  const re = /app\.(get|post|put|patch|delete)\(\s*['"]([^'"]+)['"]/g;
  for (const file of walkTs(SRC_DIR)) {
    const src = readFileSync(file, 'utf8');
    for (const m of src.matchAll(re)) {
      ops.add(`${m[1]} ${normalize(m[2])}`);
    }
  }
  return ops;
}

function specOperations(): Set<string> {
  const ops = new Set<string>();
  const lines = readFileSync(SPEC_PATH, 'utf8').split('\n');
  let currentPath: string | null = null;
  const pathRe = /^ {2}(\/[^:]*):$/;
  const methodRe = /^ {4}(get|post|put|patch|delete):$/;
  for (const line of lines) {
    const pm = pathRe.exec(line);
    if (pm) {
      currentPath = normalize(pm[1]!);
      continue;
    }
    const mm = methodRe.exec(line);
    if (mm && currentPath) ops.add(`${mm[1]} ${currentPath}`);
  }
  return ops;
}

describe('OpenAPI 覆盖对拍（代码路由 ↔ hearth-v1.yaml）', () => {
  const code = codeOperations();
  const spec = specOperations();

  it('扫到了路由与契约（非空，避免脚本本身失效）', () => {
    expect(code.size).toBeGreaterThan(100);
    expect(spec.size).toBeGreaterThan(100);
  });

  it('每一条代码路由都在 OpenAPI 里有对应 (method, path)', () => {
    const missing = [...code].filter((op) => !spec.has(op)).sort();
    expect(missing, `OpenAPI 缺少 ${missing.length} 条路径：\n${missing.join('\n')}`).toEqual([]);
  });

  it('路径参数写法归一后，代码与文档的路径集合一致或文档为超集', () => {
    const codePaths = new Set([...code].map((op) => op.split(' ')[1]));
    const specPaths = new Set([...spec].map((op) => op.split(' ')[1]));
    // 文档可以有额外路径（预留/已下线但保留），但代码里的路径必须都在文档中。
    const orphan = [...codePaths].filter((p) => !specPaths.has(p));
    expect(orphan).toEqual([]);
  });

  it('所有方法都在受支持的集合内', () => {
    for (const op of code) expect(METHODS).toContain(op.split(' ')[0]);
  });
});
