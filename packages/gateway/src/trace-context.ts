/*
 * 上下文组成摘要（需求 5.4）：只记各段的大小和引用的 ID，不存原文（原文可能含隐私）。
 * 上下文文本的约定格式见 @hearth/butler 的 buildContext：每行 "- …"，段落由空行分隔，
 * 记忆行带 [mem_xxx]，事务行带 [mat_xxx]。
 */

export interface ContextSummary {
  chars: number;
  /** 粗略 token 数（中文约 1 字 ≈ 1 token，英文约 4 字符 ≈ 1 token，取保守估计） */
  tokens: number;
  lines: number;
  memoryIds: string[];
  matterIds: string[];
  /** 外部资料段的数量（被「资料」标签包裹的块） */
  materials: number;
}

const MEM = /\bmem_[a-f0-9]{32}\b/g;
const MAT = /\bmat_[a-f0-9]{32}\b/g;

export function estimateTokens(text: string): number {
  let cjk = 0;
  for (const ch of text) if (ch >= '\u3400' && ch <= '\u9fff') cjk++;
  return Math.ceil(cjk + (text.length - cjk) / 4);
}

export function summarizeContext(ctx: string | undefined): ContextSummary | null {
  if (!ctx) return null;
  const uniq = (xs: Iterable<string>) => [...new Set(xs)].slice(0, 50);
  return {
    chars: ctx.length,
    tokens: estimateTokens(ctx),
    lines: ctx.split('\n').length,
    memoryIds: uniq(ctx.match(MEM) ?? []),
    matterIds: uniq(ctx.match(MAT) ?? []),
    materials: (ctx.match(/<资料>/g) ?? []).length,
  };
}
