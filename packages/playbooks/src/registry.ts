import { existsSync, readFileSync, readdirSync, statSync, watch } from 'node:fs';
import { join } from 'node:path';
import { parse as parseYaml, stringify as stringifyYaml } from 'yaml';
import type { Logger } from '@hearth/core';
import { playbookSchema } from './schema.js';
import type { Playbook } from './schema.js';

/** 解析一份 YAML 文本。失败时抛出带位置信息的错误（给 `hearthd playbooks check` 用）。 */
export function parsePlaybook(text: string, source = '(内存)'): Playbook {
  const raw = parseYaml(text) as unknown;
  const r = playbookSchema.safeParse(raw);
  if (!r.success) {
    const issues = r.error.issues.map((i) => `  - ${i.path.join('.') || '(根)'}：${i.message}`).join('\n');
    throw new Error(`剧本 ${source} 校验失败：\n${issues}`);
  }
  return r.data;
}

/** 序列化（往返测试：合法剧本 serialize → parse 得到等价对象）。 */
export function serializePlaybook(p: Playbook): string {
  return stringifyYaml(p, { sortMapEntries: false });
}

/**
 * 剧本注册表：从目录加载 *.yaml，支持热加载（文件变化后 1 秒内生效）。
 * 单个文件出错只跳过该文件并记日志，不影响其他剧本。
 */
export class PlaybookRegistry {
  private byId = new Map<string, Playbook>();
  private errors: Array<{ file: string; error: string }> = [];
  private timer: NodeJS.Timeout | undefined;

  constructor(
    private readonly dir: string,
    private readonly logger?: Logger,
  ) {}

  /** 读取目录。返回加载到的剧本数。 */
  load(): number {
    const next = new Map<string, Playbook>();
    const errors: Array<{ file: string; error: string }> = [];
    if (existsSync(this.dir) && statSync(this.dir).isDirectory()) {
      for (const f of readdirSync(this.dir).filter((n) => /\.ya?ml$/.test(n) && !n.startsWith('_')).sort()) {
        try {
          const p = parsePlaybook(readFileSync(join(this.dir, f), 'utf8'), f);
          if (next.has(p.id)) throw new Error(`剧本 ID 重复：${p.id}`);
          next.set(p.id, p);
        } catch (err) {
          errors.push({ file: f, error: err instanceof Error ? err.message : String(err) });
          this.logger?.warn({ file: f, err: errors.at(-1)?.error }, '剧本加载失败，已跳过');
        }
      }
    }
    this.byId = next;
    this.errors = errors;
    return next.size;
  }

  /** 开始监听目录变化（防抖 1 秒）。目录不存在时不监听。 */
  watch(): void {
    if (!existsSync(this.dir)) return;
    try {
      watch(this.dir, () => {
        if (this.timer) clearTimeout(this.timer);
        this.timer = setTimeout(() => this.load(), 1000);
      }).unref();
    } catch (err) {
      this.logger?.warn({ err }, '无法监听剧本目录，修改剧本需要重启');
    }
  }

  get(id: string): Playbook | undefined {
    return this.byId.get(id);
  }

  list(): Playbook[] {
    return [...this.byId.values()];
  }

  loadErrors(): ReadonlyArray<{ file: string; error: string }> {
    return this.errors;
  }

  /**
   * 为一件事务找最合适的剧本：先按 kind 精确匹配，再按关键词命中数。没有命中返回 undefined。
   * 导出为方法以便在没有模型参与时也能自动套用（事务创建后）。
   */
  match(input: { kind?: string | null; title: string; detail?: string | null }): Playbook | undefined {
    return matchPlaybook(this.list(), input);
  }
}

export function matchPlaybook(
  list: readonly Playbook[],
  input: { kind?: string | null; title: string; detail?: string | null },
): Playbook | undefined {
  const text = `${input.title} ${input.detail ?? ''}`;
  let best: { p: Playbook; score: number } | undefined;
  for (const p of list) {
    let score = 0;
    if (input.kind && p.kinds.includes(input.kind)) score += 2;
    for (const k of p.keywords) if (text.includes(k)) score += 3;
    // kind 只是泛类型（如 todo）时，没有关键词命中不算匹配，避免误套
    if (score < 3) continue;
    if (!best || score > best.score) best = { p, score };
  }
  return best?.p;
}
