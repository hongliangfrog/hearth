import type { ChatMessage, ContentPart, Sensitivity } from '@hearth/core';
import { maxSensitivity } from '@hearth/core';
import { RULES } from './rules.js';
import type { DetectionRule } from './rules.js';

export interface Finding {
  ruleId: string;
  level: Exclude<Sensitivity, 'public'>;
  /** 出现在第几条消息 */
  messageIndex: number;
}

export interface InspectResult {
  sensitivity: Sensitivity;
  findings: Finding[];
  /** 判定理由（规则 ID 或策略名），写入审计，不含原文 */
  reasons: string[];
}

export interface RedactResult {
  messages: ChatMessage[];
  redactions: number;
}

export interface PrivacyGuardOptions {
  /** 未命中任何规则的 user 消息视为什么级别 */
  defaultUserSensitivity: 'public' | 'private';
  /** system 消息按 private 处理，还是按规则检测 */
  systemMessages: 'private' | 'inspect';
}

/** 数据分类标记：Hearth 工具返回的个人数据带有此前缀，模型网关据此判定为 private。 */
export const PRIVATE_DATA_MARKER = '[hearth:private]';

/**
 * 隐私守卫：判定一次模型请求的敏感级别，并对 secret 级内容打码。
 *
 * 判定规则（取所有消息中的最高级别）：
 * 1. tool 消息（工具返回结果）：一律 private（工具返回的通常是个人数据）；
 * 2. 含 PRIVATE_DATA_MARKER 的内容：private；
 * 3. system 消息：默认 private（引擎系统提示中通常带有用户记忆）；
 * 4. 命中检测规则：取规则级别；
 * 5. 其余 user 消息：取 defaultUserSensitivity；assistant 消息：public。
 *
 * 多轮对话中只要出现过 private 内容，整个请求就按 private 处理。这是保证不泄露的代价。
 */
export class PrivacyGuard {
  constructor(
    private readonly options: PrivacyGuardOptions,
    private readonly rules: readonly DetectionRule[] = RULES,
  ) {}

  inspect(messages: readonly ChatMessage[]): InspectResult {
    let sensitivity: Sensitivity = 'public';
    const findings: Finding[] = [];
    const reasons = new Set<string>();

    messages.forEach((msg, index) => {
      const text = messageText(msg);

      if (msg.role === 'tool') {
        sensitivity = maxSensitivity(sensitivity, 'private');
        reasons.add('tool_result');
      }
      if (text.includes(PRIVATE_DATA_MARKER)) {
        sensitivity = maxSensitivity(sensitivity, 'private');
        reasons.add('hearth_marker');
      }
      if (msg.role === 'system' && this.options.systemMessages === 'private') {
        sensitivity = maxSensitivity(sensitivity, 'private');
        reasons.add('system_prompt');
      }
      if (msg.role === 'user' && this.options.defaultUserSensitivity === 'private') {
        sensitivity = maxSensitivity(sensitivity, 'private');
        reasons.add('default_user_private');
      }

      for (const rule of this.rules) {
        for (const match of text.matchAll(rule.pattern)) {
          if (rule.validate && !rule.validate(match[0])) continue;
          findings.push({ ruleId: rule.id, level: rule.level, messageIndex: index });
          sensitivity = maxSensitivity(sensitivity, rule.level);
          reasons.add(rule.id);
          break;
        }
      }
    });

    return { sensitivity, findings, reasons: [...reasons] };
  }

  /** 对 secret 级内容打码（返回新数组，不修改入参）。 */
  redactSecrets(messages: readonly ChatMessage[]): RedactResult {
    let redactions = 0;
    const secretRules = this.rules.filter((r) => r.level === 'secret' && r.mask);

    const redactText = (text: string): string => {
      let out = text;
      for (const rule of secretRules) {
        out = out.replace(rule.pattern, (match) => {
          if (rule.validate && !rule.validate(match)) return match;
          redactions++;
          return rule.mask ? rule.mask(match) : '[已隐藏]';
        });
      }
      return out;
    };

    const result = messages.map((msg): ChatMessage => {
      if (typeof msg.content === 'string') return { ...msg, content: redactText(msg.content) };
      if (Array.isArray(msg.content)) {
        return {
          ...msg,
          content: msg.content.map(
            (part): ContentPart =>
              part.type === 'text' && typeof part.text === 'string'
                ? { ...part, text: redactText(part.text) }
                : part,
          ),
        };
      }
      return msg;
    });
    return { messages: result, redactions };
  }

  /** 单段文本的检测（用于工具结果标注、手机端同步等场景）。 */
  inspectText(text: string): Sensitivity {
    return this.inspect([{ role: 'assistant', content: text }]).sensitivity;
  }
}

/** 提取消息中的全部文本（含 tool_calls 参数），用于检测。 */
export function messageText(msg: ChatMessage): string {
  const parts: string[] = [];
  if (typeof msg.content === 'string') parts.push(msg.content);
  else if (Array.isArray(msg.content)) {
    for (const p of msg.content) if (typeof p.text === 'string') parts.push(p.text);
  }
  if (Array.isArray(msg.tool_calls)) parts.push(JSON.stringify(msg.tool_calls));
  return parts.join('\n');
}

/** 请求中是否包含图片输入。 */
export function hasImageInput(messages: readonly ChatMessage[]): boolean {
  return messages.some(
    (m) =>
      Array.isArray(m.content) &&
      m.content.some((p) => p.type === 'image_url' || p.type === 'input_image'),
  );
}
