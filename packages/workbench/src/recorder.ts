import { createHash } from 'node:crypto';
import { appendFileSync, existsSync, mkdirSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { HearthError } from '@hearth/core';
import type { WbScriptStep } from './case.js';

/*
 * 模型响应的录制与回放（docs/R05_PLAN.md W5.1、W5.5）。
 *
 * 键 = 请求的稳定哈希（消息与工具清单先规范化的再哈希：键排序、数组保序）。
 * 同一份请求永远落在同一个键上，因此 `--replay` 全程不联网也能复现同样的对话。
 *
 * 本轮（W5）没有网络，录制来自手写的"脚本化假模型"：这类条目把键写成
 * `scripted:<用例>:<轮次>`，回放时按用例顺序取用。报告会把它们标成 `scripted`，
 * 主人允许联网后用 `--record` 生成真实录制替换——两种条目可以放在同一个文件里。
 */

export type Role = 'system' | 'user' | 'assistant' | 'tool';

export interface ModelMessage {
  role: Role;
  content: string;
  /** role=tool 时对应的调用 ID */
  toolCallId?: string;
}

/** 发给模型的工具描述（OpenAI function 形状，参数用 JSON Schema）。 */
export interface ModelToolSpec {
  name: string;
  description: string;
  parameters: Record<string, unknown>;
}

export interface ModelRequest {
  model: string;
  messages: ModelMessage[];
  tools: ModelToolSpec[];
}

export interface ModelToolCall {
  id: string;
  name: string;
  args: Record<string, unknown>;
}

export interface ModelReply {
  text: string;
  tool_calls?: ModelToolCall[];
}

export interface Model {
  complete(req: ModelRequest): Promise<ModelReply>;
}

export interface RecordingEntry {
  key: string;
  case?: string;
  turn?: number;
  /** 脚本化条目（不是真实模型输出），报告据此标记，避免"看起来像真录制" */
  scripted?: boolean;
  model?: string;
  request?: ModelRequest;
  reply: ModelReply;
}

/** 规范化 JSON：对象按键排序，数组保持顺序，undefined 丢掉。 */
export function canonical(value: unknown): string {
  if (value === null || value === undefined) return 'null';
  if (typeof value !== 'object') return JSON.stringify(value) ?? 'null';
  if (Array.isArray(value)) return `[${value.map((v) => canonical(v)).join(',')}]`;
  const obj = value as Record<string, unknown>;
  const parts = Object.keys(obj)
    .sort()
    .filter((k) => obj[k] !== undefined)
    .map((k) => `${JSON.stringify(k)}:${canonical(obj[k])}`);
  return `{${parts.join(',')}}`;
}

/** 请求的稳定哈希（sha256 十六进制）。 */
export function requestKey(req: ModelRequest): string {
  const payload = canonical({
    model: req.model,
    messages: req.messages.map((m) => ({
      role: m.role,
      content: m.content,
      tool_call_id: m.toolCallId ?? null,
    })),
    tools: [...req.tools]
      .sort((a, b) => a.name.localeCompare(b.name))
      .map((t) => ({ name: t.name, description: t.description, parameters: t.parameters })),
  });
  return createHash('sha256').update(payload).digest('hex');
}

export function scriptedKey(caseId: string, turn: number): string {
  return `scripted:${caseId}:${turn}`;
}

/**
 * 用例自带的 `script` → 脚本化回放条目（docs/R05_PLAN.md W5.5 第 1 步）。
 *
 * 一条 = 模型的一次输出。这些条目**不是**真实模型的产物，所以键写成
 * `scripted:<用例>:<轮次>` 而不是请求哈希：永远不会被别的用例误命中，
 * 报告里也能一眼看出这条用例还在吃脚本。真实录制上线后按请求哈希命中，优先于脚本。
 */
export function caseScriptEntries(
  caseId: string,
  script: readonly WbScriptStep[],
): RecordingEntry[] {
  return script.map((step, turn) => {
    const reply: ModelReply = step.call
      ? {
          text: step.text ?? '',
          tool_calls: [{ id: step.id ?? `c${turn + 1}`, name: step.call, args: step.args ?? {} }],
        }
      : { text: step.reply ?? step.text ?? '' };
    return { key: scriptedKey(caseId, turn), case: caseId, turn, scripted: true, reply };
  });
}

/** 解析 JSONL。空行忽略，坏行报行号（用例几十条，坏一行就要能立刻定位）。 */
export function parseRecordings(text: string): RecordingEntry[] {
  const out: RecordingEntry[] = [];
  text.split('\n').forEach((line, i) => {
    const t = line.trim();
    if (!t) return;
    let raw: unknown;
    try {
      raw = JSON.parse(t);
    } catch {
      throw new HearthError('bad_recording', `录制第 ${i + 1} 行不是合法 JSON`, 400);
    }
    const e = raw as Partial<RecordingEntry> & { reply?: ModelReply };
    if (!e || typeof e !== 'object' || !e.reply || typeof e.reply.text !== 'string') {
      throw new HearthError('bad_recording', `录制第 ${i + 1} 行缺少 reply.text`, 400);
    }
    if (typeof e.key !== 'string' || !e.key) {
      throw new HearthError('bad_recording', `录制第 ${i + 1} 行缺少 key`, 400);
    }
    out.push({
      key: e.key,
      case: typeof e.case === 'string' ? e.case : undefined,
      turn: typeof e.turn === 'number' ? e.turn : undefined,
      scripted: e.scripted === true,
      model: typeof e.model === 'string' ? e.model : undefined,
      request: e.request,
      reply: {
        text: e.reply.text,
        ...(Array.isArray(e.reply.tool_calls) ? { tool_calls: e.reply.tool_calls } : {}),
      },
    });
  });
  return out;
}

export function recordingLine(entry: RecordingEntry): string {
  return `${JSON.stringify(entry)}\n`;
}

/**
 * 回放模型：先用请求哈希精确命中（真实录制的路径），
 * 命不中再按"本用例的脚本条目顺序"取下一条（手写回放的捷径）。
 * 两条路都走空时如实失败——绝不编造回复让用例蒙过去。
 */
export class ReplayModel implements Model {
  private readonly byKey = new Map<string, RecordingEntry>();
  private readonly queue: RecordingEntry[];
  private pos = 0;

  constructor(
    entries: readonly RecordingEntry[],
    readonly caseId: string,
    /** 录制模式要关脚本回退：否则脚本条目会被当成“已录到”，真实模型永远问不上。
     *  只在构造时用一次，不存字段（存了也没人读，tsc 的 noUnusedLocals 会报）。*/
    opts: { scriptedFallback?: boolean } = {},
  ) {
    for (const e of entries) {
      if (e.case && e.case !== caseId) continue;
      this.byKey.set(e.key, e);
    }
    this.queue =
      opts.scriptedFallback === false
        ? []
        : entries
            .filter((e) => e.scripted && e.case === caseId)
            .sort((a, b) => (a.turn ?? 0) - (b.turn ?? 0));
  }

  /** 这一条用例的脚本条目里有真实模型录制吗（没有就说明还需要 --record）。 */
  get scripted(): boolean {
    return this.queue.length > 0;
  }

  /** 命不中返回 undefined：录制模式靠它判断“这一轮要不要去问真实模型”。 */
  tryComplete(req: ModelRequest): ModelReply | undefined {
    const exact = this.byKey.get(requestKey(req));
    if (exact) return exact.reply;
    const next = this.queue[this.pos];
    if (next) {
      this.pos += 1;
      return next.reply;
    }
    return undefined;
  }

  async complete(req: ModelRequest): Promise<ModelReply> {
    const hit = this.tryComplete(req);
    if (hit) return hit;
    throw new HearthError(
      'no_recording',
      `用例 ${this.caseId} 的第 ${this.pos + 1} 轮没有可用的模型回复（既没命中请求哈希，脚本条目也用完了）`,
      400,
    );
  }
}

/** 录制包装：把真实（或代理）模型的每次问答原样写进文件。 */
export class RecordingModel implements Model {
  constructor(
    private readonly delegate: Model,
    private readonly sink: (entry: RecordingEntry) => void,
    private readonly caseId: string,
  ) {}

  private turn = 0;

  async complete(req: ModelRequest): Promise<ModelReply> {
    const reply = await this.delegate.complete(req);
    const turn = this.turn;
    this.turn += 1;
    this.sink({
      key: requestKey(req),
      case: this.caseId,
      turn,
      scripted: false,
      model: req.model,
      request: req,
      reply,
    });
    return reply;
  }
}

/** 追加写一行到录制文件（目录不存在时创建）。返回文件路径。 */
export function openRecordingWriter(
  path: string,
): (entry: RecordingEntry) => void {
  mkdirSync(dirname(path), { recursive: true });
  return (entry) => appendFileSync(path, recordingLine(entry), 'utf8');
}

export function readRecordings(path: string): RecordingEntry[] {
  if (!existsSync(path))
    throw new HearthError('no_recording_file', `录制文件不存在：${path}`, 400);
  return parseRecordings(readFileSync(path, 'utf8'));
}

/** 供 CLI 拼录制文件路径用（`--record` 时按用例分文件，CI 用单个 all.jsonl）。 */
export function joinDir(dir: string, file: string): string {
  return join(dir, file);
}
