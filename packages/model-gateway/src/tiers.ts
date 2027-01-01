/*
 * 模型档位（需求 18.1、18.2）：fast / think / vision / embed 四档别名，按任务选档。
 *
 * - 档位 = models.yaml 里的一个虚拟模型别名（hearth-fast / hearth-think / hearth-vision / hearth-embed）；
 * - 别名不存在时按回退链降级（think → auto，vision → 无，fast → auto），永远不会因为缺档而失败；
 * - "前缀稳定排序"：请求消息按 稳定段 → 动态段 → 资料 的顺序排，稳定段放最前并保持逐字节不变，
 *   时间只精确到天，这样上游的前缀缓存（DeepSeek / 千问都支持）能命中，省钱又快。
 */

export type Tier = 'fast' | 'think' | 'vision' | 'embed';

export const TIER_ALIAS: Readonly<Record<Tier, string>> = {
  fast: 'hearth-fast',
  think: 'hearth-think',
  vision: 'hearth-vision',
  embed: 'hearth-embed',
};

/** 任务类型 → 档位。新增任务在这里登记一行即可。 */
export type TaskKind =
  | 'chat'
  | 'quick_capture'
  | 'title'
  | 'polish'
  | 'extract'
  | 'guardian'
  | 'suggest'
  | 'plan'
  | 'review'
  | 'patrol'
  | 'decision'
  | 'background_task'
  | 'media_item'
  | 'media_analyze'
  | 'doc_ingest'
  | 'embedding';

const TASK_TIER: Readonly<Record<TaskKind, Tier>> = {
  chat: 'fast',
  quick_capture: 'fast',
  title: 'fast',
  polish: 'fast',
  extract: 'fast',
  guardian: 'fast',
  suggest: 'fast',
  plan: 'think',
  review: 'think',
  patrol: 'think',
  decision: 'think',
  background_task: 'think',
  media_item: 'vision',
  media_analyze: 'think',
  doc_ingest: 'vision',
  embedding: 'embed',
};

export function tierForTask(task: TaskKind): Tier {
  return TASK_TIER[task];
}

/** 档位缺失时的回退链（第一个存在的别名胜出）；最后一项总是默认别名。 */
export function fallbackChain(tier: Tier, defaultAlias: string): string[] {
  switch (tier) {
    case 'fast':
      return [TIER_ALIAS.fast, defaultAlias];
    case 'think':
      return [TIER_ALIAS.think, defaultAlias];
    case 'vision':
      // 没有视觉模型就不要退回纯文本模型（会把图片丢掉），交给调用方走手机端 OCR
      return [TIER_ALIAS.vision];
    case 'embed':
      return [TIER_ALIAS.embed];
  }
}

/** 为任务选别名。没有可用别名时返回 undefined（调用方降级：OCR / 关键词检索等）。 */
export function aliasForTask(
  task: TaskKind,
  aliases: Readonly<Record<string, unknown>>,
  defaultAlias: string,
): string | undefined {
  return fallbackChain(tierForTask(task), defaultAlias).find((a) => a in aliases);
}

/**
 * 月度预算下的档位限制（需求 18.4）：
 *   < 80%  → 全部可用；
 *   80–100% → 可用但提示主人；
 *   ≥ 100% → 只保留 fast 档（think / vision 降级为 fast；embed 照常，因为它很便宜）。
 */
export type BudgetState = 'ok' | 'warn' | 'exhausted';

export function budgetState(spentCny: number, budgetCny: number): BudgetState {
  if (!(budgetCny > 0)) return 'ok';
  const r = spentCny / budgetCny;
  return r >= 1 ? 'exhausted' : r >= 0.8 ? 'warn' : 'ok';
}

export function effectiveTier(tier: Tier, state: BudgetState): Tier {
  if (state !== 'exhausted') return tier;
  return tier === 'think' ? 'fast' : tier;
}

/**
 * 别名 → 档位（费用记录用，需求 18.3）。
 * 不是四档虚拟别名（hearth-fast / think / vision / embed）时返回 'auto'，
 * 表示这次调用走的是默认别名，不属于任何档位。
 */
export function tierOfAlias(alias: string): Tier | 'auto' {
  const hit = (Object.entries(TIER_ALIAS) as Array<[Tier, string]>).find(([, a]) => a === alias);
  return hit ? hit[0] : 'auto';
}

// ---------------------------------------------------------------------------
// 前缀稳定排序
// ---------------------------------------------------------------------------

export interface PromptParts {
  /** 稳定段：人设、规则、工具说明。同一个人同一个设置下逐字节不变 */
  stable: string;
  /** 动态段：今天的日期（只到天）、情境、最近状态。每天至多变一次 */
  dynamic: string;
  /** 资料段：检索到的记忆、外部内容。每轮都变，放最后 */
  materials: string;
}

/** 把时间精确到"天"，避免时刻（时:分）让前缀缓存每分钟失效。 */
export function dayStamp(d: Date, timeZone: string): string {
  const parts = new Intl.DateTimeFormat('zh-CN', {
    timeZone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    weekday: 'short',
  }).formatToParts(d);
  const get = (t: string) => parts.find((p) => p.type === t)?.value ?? '';
  return `${get('year')}-${get('month')}-${get('day')}（${get('weekday')}）`;
}

/** 组装系统提示：稳定段在最前且内容原样，动态段其次，资料段最后。空段跳过。 */
export function assembleSystemPrompt(parts: PromptParts): string {
  return [parts.stable, parts.dynamic, parts.materials].filter((s) => s.trim() !== '').join('\n\n');
}

/** 两次系统提示共享的最长公共前缀长度（测试与诊断用：越长缓存越好）。 */
export function sharedPrefixLength(a: string, b: string): number {
  const n = Math.min(a.length, b.length);
  let i = 0;
  while (i < n && a.charCodeAt(i) === b.charCodeAt(i)) i++;
  return i;
}
