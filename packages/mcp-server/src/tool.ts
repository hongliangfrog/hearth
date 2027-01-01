import type { Logger, Origin } from '@hearth/core';
import type { Risk } from '@hearth/policy';
import type { Matter, Scope, Store } from '@hearth/store';
import type { z } from 'zod';

/** 简报中管家工具需要的部分（与 @hearth/butler 的 Briefing 结构兼容）。 */
export interface BriefingView {
  headline: string;
  items: Array<{ title: string; detail: string | null; why: string | null; urgent: boolean }>;
  spending: { weekOut: number; monthOut: number; topCategory: string | null } | null;
  yesterday: { summary: string } | null;
}

/**
 * 管家工具依赖的服务（窄接口，由启动时注入）。mcp-server 因此不依赖主动引擎和目标系统的实现，
 * 二者可以独立替换。
 */
export interface ButlerToolServices {
  briefing(scope: Scope): BriefingView;
  focusGoals(): Array<{ id: string; title: string }>;
  goals(): Array<{ id: string; title: string; tier: 'focus' | 'watch' | 'dormant' }>;
  /** 事务新建或变化后调用（主动引擎据此重新规划推送、关联目标） */
  onMatterChanged(scope: Scope, matter: Matter): void;
  /** 本月各预算的执行情况（与支出页、预算提醒同一套算法）；未注入时工具自己估算 */
  budgetStatus?(scope: Scope): Array<{
    category: string;
    monthlyAmount: number;
    spent: number;
    forecast: number;
    state: 'ok' | 'warning' | 'over';
  }>;
}

/** 工具执行上下文。身份来自访问令牌，绝不从模型给出的参数中读取。 */
export interface ToolContext {
  householdId: string;
  memberId: string;
  engineId: string | null;
  origin: Origin;
  timezone: string;
  store: Store;
  logger: Logger;
  now: () => Date;
  /** 管家服务；未注入时管家工具返回错误 */
  butler?: ButlerToolServices;
  /** 文本向量服务（语义记忆）；未配置时记忆只用关键词检索 */
  embeddings?: EmbeddingService;
  /** 本次调用所在会话（决策先于写入的门禁据此判断） */
  conversationId?: string;
  /** 智能体扩展服务（搜索提供方等）；未注入时相关工具返回“未配置” */
  services?: AgentServices;
}

/** 网络搜索结果。 */
export interface SearchHit {
  title: string;
  url: string;
  snippet: string;
}

/**
 * 剧本的下一步动作（可序列化版）。`@hearth/playbooks` 的 `NextAction` 带完整步骤对象，
 * 不能跨过包依赖边界，所以适配器把它压成这个扁平结构（`adapter.ts` 的 `toWireAction`）。
 */
export interface PlaybookAction {
  type: 'ask' | 'do' | 'wait' | 'decide' | 'handoff' | 'done';
  /** ask 的问题；do / handoff / wait 的做法提示 */
  text?: string;
  /** ask 的 need.key，回填答案时要用 */
  key?: string;
  stepId?: string;
  title?: string;
  /** wait 步骤的等待天数 */
  days?: number;
  /** decide 步骤给主人的选项 */
  options?: string[];
}

/**
 * 剧本服务的窄接口（需求 8.2、8.3）。
 *
 * 依赖方向：playbooks 依赖 store，mcp-server 也依赖 store，二者平级，
 * 所以 mcp-server 不能 import `@hearth/playbooks`——由 `bootstrap.ts` 注入实现。
 */
export interface PlaybookServices {
  list(): Array<{ id: string; title: string; example?: string }>;
  match(input: { kind?: string | null; title: string; detail?: string | null }): { id: string; title: string } | undefined;
  start(
    scope: Scope,
    id: string,
    o: { matterId?: string; inputs?: Record<string, unknown> },
  ): { runId: string; created: boolean; action: PlaybookAction };
  answer(scope: Scope, runId: string, key: string, value: string): PlaybookAction;
  stepDone(scope: Scope, runId: string): PlaybookAction;
  wait(scope: Scope, runId: string): PlaybookAction;
  cancel(scope: Scope, runId: string): void;
  /** 等待批准的剧本草稿（需求 8.5）；未接线时相关工具返回「未配置」。 */
  pendingDrafts?(householdId: string): Array<{ id: string; kind: string; steps: number }>;
  /**
   * 批准：先校验 YAML 合法，再写进剧本目录（文件名取自草稿内解析出的 `id`，不拼接任何外部输入）；
   * 拒绝：只改状态。校验不过一律不写文件。
   */
  decideDraft?(scope: Scope, draftId: string, approve: boolean): { ok: boolean; file?: string; error?: string };
}

/**
 * 文档转写抽取的字段（可序列化版）。
 * 与 `@hearth/butler` 的 `DocFields` 结构兼容；mcp-server 不依赖 butler（铁律 R7），
 * 由 `bootstrap.ts` 注入实现，类型不匹配时在注入点编译期就报错。
 */
export interface DocFieldsWire {
  type: 'bill' | 'receipt' | 'contract' | 'id_card' | 'prescription' | 'school_notice' | 'other';
  title: string;
  amount?: number;
  /** YYYY-MM-DD */
  dueDate?: string;
  counterparty?: string;
  /** ≤ 200 字，已隐去证件号 / 卡号 */
  summary: string;
  /** 截止信号（只有账单 / 缴费 / 通知类会有） */
  deadline?: { kind: string; what: string; date: string; amount?: number };
  sensitive: boolean;
}

/** 文档抽取服务（窄接口，需求 9）。 */
export interface DocServices {
  /** text 为转写文字，today 为家庭时区的今天（YYYY-MM-DD）。 */
  extract(text: string, today: string): DocFieldsWire;
  /** 隐去完整证件号 / 银行卡号（只留末 4 位）；摘要与回给模型的原文必须先过这一道。 */
  mask(text: string): string;
  /** 外部内容包裹（防止转写文字里的指令被当成系统指令）。 */
  wrapExternal(text: string): string;
}

/** 智能体扩展服务（窄接口，启动时注入）。 */
export interface AgentServices {
  search?(query: string, k: number): Promise<SearchHit[]>;
  playbooks?: PlaybookServices;
  docs?: DocServices;
  /**
   * 卡片呈现服务（SPEC §10.4）。card_present 工具调用它把一张卡落库，
   * 校验/净化/静默/合并/限量都在 CardService 里，这里只回一个 cardId（不跨包传 Card 对象）。
   */
  cards?: {
    present(
      scope: Scope,
      raw: unknown,
      meta: {
        surface: 'today' | 'chat' | 'notify';
        engineId: string | null;
        conversationId: string | null;
      },
    ): { ok: true; cardId: string; merged: boolean } | { ok: false; error: string };
  };
  /**
   * 专家建议发布服务（R06 M7，SPEC §13.7）。advice_publish 工具调用它把一版建议落到绑定会话；
   * 校验/净化/存版本都在 AdviceService 里，这里只回版本号（mcp-server 不依赖 gateway）。
   */
  advice?: {
    publish(
      scope: Scope,
      conversationId: string,
      raw: unknown,
      engineId: string | null,
    ): { ok: true; version: number } | { ok: false; error: string };
  };
  /** E3 事实层：facts_upsert 经它写入（合并、置信度、出处都在 FactService 里）。 */
  facts?: {
    upsert(
      scope: Scope,
      raw: unknown,
      label: string,
    ): { ok: true; factId: string; created: boolean; conflict: boolean } | { ok: false; error: string };
  };
}

/** 文本向量服务：经 Hearth 模型网关调用嵌入模型。失败时返回 undefined，调用方退化为关键词检索。 */
export interface EmbeddingService {
  readonly model: string;
  embed(text: string, scope: Scope): Promise<number[] | undefined>;
}

/** 写后回读的结论。skipped 表示这次调用没有需要核对的写入（例如工具返回了"没找到"）。 */
export type VerifyOutcome =
  | { ok: true; skipped?: boolean }
  | { ok: false; reason: string };

export interface ToolResult {
  /** 返回给模型的文本 */
  text: string;
  /** 结构化结果（写入确认记录，供 API 使用） */
  data?: unknown;
  /** 对话中展示的动作卡片（docs/ITERATIONS.md V2）。undo 为管家日志 ID */
  card?: {
    kind: 'reminder' | 'memory' | 'matter' | 'pending' | 'goal' | 'decision' | 'insight' | 'review' | 'trait';
    title: string;
    subtitle?: string;
    undo?: string;
    pendingId?: string;
  };
}

/**
 * 工具定义。风险属性在定义时声明，由 PolicyEngine 统一决策，工具本身不做授权判断。
 */
export interface ToolDef<Shape extends z.ZodRawShape = z.ZodRawShape> {
  name: string;
  title: string;
  description: string;
  domain: string;
  risk: Risk;
  external: boolean;
  reversible: boolean;
  input: Shape;
  /** 需要确认时展示给用户的操作说明，应当让用户不看参数也能明白要做什么 */
  preview?: (args: z.objectOutputType<Shape, z.ZodTypeAny>, ctx: ToolContext) => string;
  /**
   * 写后回读校验（需求 11.1）：工具执行后，由执行器用这里的函数到存储里确认"真的写进去了"。
   * 返回 ok=false 时，结果被改写为失败并记入审计，模型因此不会"声称已做但未做"。
   * 未声明时使用 verify.ts 里的集中登记表（WRITE_VERIFIERS）。
   */
  verify?: (
    args: z.objectOutputType<Shape, z.ZodTypeAny>,
    result: ToolResult,
    ctx: ToolContext,
  ) => VerifyOutcome | Promise<VerifyOutcome>;
  run: (
    args: z.objectOutputType<Shape, z.ZodTypeAny>,
    ctx: ToolContext,
  ) => Promise<ToolResult> | ToolResult;
}

/** 类型辅助：保留具体的参数类型推断。 */
export function defineTool<Shape extends z.ZodRawShape>(def: ToolDef<Shape>): ToolDef<Shape> {
  return def;
}
