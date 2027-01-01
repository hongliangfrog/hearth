/** 数据敏感级别：决定内容能被哪些信任区的模型处理。 */
export type Sensitivity = 'public' | 'private' | 'secret';

const SENSITIVITY_RANK: Record<Sensitivity, number> = { public: 0, private: 1, secret: 2 };

export function maxSensitivity(a: Sensitivity, b: Sensitivity): Sensitivity {
  return SENSITIVITY_RANK[a] >= SENSITIVITY_RANK[b] ? a : b;
}

/** 模型来源的信任区。 */
export type Zone = 'home' | 'device' | 'self_remote' | 'cloud';

/** 推理调度优先级。 */
export type Priority = 'interactive' | 'deadline' | 'batch';

export const PRIORITIES: readonly Priority[] = ['interactive', 'deadline', 'batch'];

export function isPriority(value: unknown): value is Priority {
  return typeof value === 'string' && (PRIORITIES as readonly string[]).includes(value);
}

/** 请求来源：交给授权模块判断风险。 */
export type Origin = 'user' | 'schedule' | 'event' | 'untrusted_content';

/** 数据可见性。 */
export type Visibility = 'private' | 'household';

/** OpenAI 兼容的消息内容片段。 */
export interface ContentPart {
  type: string;
  text?: string;
  [key: string]: unknown;
}

/** OpenAI 兼容的对话消息（只约束 Hearth 需要读取的字段，其余字段原样透传）。 */
export interface ChatMessage {
  role: string;
  content?: string | ContentPart[] | null;
  tool_calls?: unknown[];
  [key: string]: unknown;
}
