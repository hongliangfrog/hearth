import type { Card, Origin } from '@hearth/core';

/**
 * 智能体引擎适配接口。Hearth 通过它驱动任意框架（Hermes、DeepSeek Harness、其他），
 * 手机和网页只与 Hearth 通信，不直接接触引擎。
 */

export interface EngineCapabilities {
  streaming: boolean;
  toolEvents: boolean;
  cancel: boolean;
  backgroundTasks: boolean;
  nativeMemory: boolean;
  nativeSkills: boolean;
  multimodalInput: boolean;
  /**
   * 引擎自己存不存会话上下文（需求 2.3）。为 true 时 Hearth 会记下会话映射，
   * 下一轮不再重发历史；不支持的引擎写了映射也不会生效，所以宁缺勿滥。
   */
  sessionResume?: boolean;
}

/**
 * 动作卡片（docs/ITERATIONS.md V2）：管家做成的一件事，界面渲染成卡片，可一键撤销或打开。
 * undo 为管家日志条目 ID（POST /api/v1/journal/:id/undo）。
 */
export interface ActionCard {
  kind: 'reminder' | 'memory' | 'matter' | 'pending' | 'goal' | 'decision' | 'insight' | 'review' | 'trait';
  title: string;
  subtitle?: string;
  /** 可撤销时为管家日志 ID */
  undo?: string;
  /** 待确认时为确认编号 */
  pendingId?: string;
}

/** 结果卡的线上格式（与 gateway 的 ResultCard 一致；放在 engine 包里避免反向依赖）。 */
export interface ResultCardPayload {
  v: 1;
  done: Array<{
    kind: ActionCard['kind'];
    title: string;
    subtitle?: string;
    undo?: string;
  }>;
  decide: Array<{
    title: string;
    subtitle?: string;
    pendingId?: string;
    options?: string[];
    matterId?: string;
  }>;
  next: Array<{ text: string; at?: string }>;
  issues: string[];
}

/** 统一事件：各引擎的输出都转换成这几种。与 contracts/events/engine-event.schema.json 一致。 */
export type EngineEvent =
  | { type: 'text'; delta: string }
  | { type: 'tool_call'; id: string; name: string; args?: unknown }
  | { type: 'tool_result'; id: string; ok: boolean; summary?: string; card?: ActionCard }
  /** 回答完成后“接着问”的建议（V2） */
  | { type: 'suggestions'; items: string[] }
  /**
   * 本轮结果卡（需求 11.3，可选字段，旧客户端忽略）：已办 / 等你决定 / 下一步。
   * 由 Hearth 在收尾时合成并与审计核对，引擎不直接产生。
   */
  | { type: 'result_card'; card: ResultCardPayload }
  /**
   * 呈现卡（R06 R1）：引擎调 `card_present` 递交的一张卡。服务端是透传，
   * 真正的落库与校验在 CardService（contracts/cards/card.schema.json 为契约）。
   */
  | { type: 'card'; card: Card }
  | { type: 'done'; usage?: { inputTokens?: number; outputTokens?: number } }
  | { type: 'error'; code: string; message: string; retryable: boolean };

export interface HistoryMessage {
  role: 'user' | 'assistant';
  content: string;
}

export interface EngineTurn {
  memberId: string;
  /** Hearth 会话 ID（引擎可用于关联自己的会话） */
  conversationId: string;
  origin: Origin;
  /** Hearth 保存的历史消息（正序，不含本轮输入） */
  history: HistoryMessage[];
  input: string;
  /** Hearth 注入的上下文，例如相关记忆 */
  context?: string;
  /**
   * 续接本轮（需求 2.3）：Hearth 里已经有这个引擎的会话映射，引擎那边自己带着历史。
   * 为 true 时适配器不再把 `<earlier-conversation>` 重复塞进输入，省一大截 token。
   */
  resumed?: boolean;
  /**
   * 引擎侧的会话 key（如 dsh 的 sessionId），由 Hearth 持久化在 engine_session 表。
   * 通常等于 conversationId；但会话重建（D1）会换一个新的 key 以绕开引擎磁盘里
   * 那个已存在、无法再打开的旧会话。缺省时适配器按 conversationId 处理。
   */
  engineSessionId?: string;
}

export interface ProvisioningCheck {
  id: string;
  ok: boolean | null; // null：无法自动检查，需人工确认
  detail: string;
}

export interface ProvisioningReport {
  engineId: string;
  ok: boolean;
  checks: ProvisioningCheck[];
}

export interface AgentEngine {
  readonly id: string;
  capabilities(): EngineCapabilities;
  health(): Promise<{ ok: boolean; detail?: string }>;
  /**
   * 检查引擎配置：模型是否指向 Hearth 模型网关、工具是否指向 Hearth MCP、
   * 是否关闭了高风险的自带工具、是否无法直接访问外网。未通过的引擎不应启用。
   */
  verifyProvisioning(): Promise<ProvisioningReport>;
  send(turn: EngineTurn, signal: AbortSignal): AsyncIterable<EngineEvent>;
}
