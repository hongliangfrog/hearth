import type { ChatMessage, Logger, Priority, Sensitivity } from '@hearth/core';
import { HearthError, errorMessage } from '@hearth/core';
import type { PrivacyGuard } from '@hearth/privacy';
import { hasImageInput } from '@hearth/privacy';
import type { AuditRepo } from '@hearth/store';
import type { ModelRegistry } from './registry.js';
import { joinUrl } from './registry.js';
import type { Candidate } from './router.js';
import { route } from './router.js';
import { withSameProviderRetry } from './retry.js';

/** 调用方身份（来自访问令牌）。 */
export interface Caller {
  householdId: string;
  memberId: string;
  engineId: string | null;
}

export interface ChatRequestBody {
  model?: string;
  messages: ChatMessage[];
  stream?: boolean;
  tools?: unknown[];
  [key: string]: unknown;
}

export interface GatewayResponse {
  status: number;
  headers: Record<string, string>;
  /** 流式时为上游字节流（已接入审计统计），否则为完整 JSON 文本 */
  body: ReadableStream<Uint8Array> | string;
  /** 本次路由结果，便于调用方在响应头或日志中说明 */
  route: { provider: string; model: string; zone: string; sensitivity: Sensitivity };
}

export interface GatewayOptions {
  localOnly: () => boolean;
  /**
   * 每次成功调用后回报用量（需求 18.3）：由启动代码写入 model_usage 并估算费用。
   * 失败不影响请求。
   */
  onUsage?: (info: {
    caller: Caller;
    alias: string;
    modelId: string;
    promptTokens: number;
    outputTokens: number;
  }) => void;
  /**
   * 预算状态（需求 18.4）：exhausted 时，think 档别名降级为 fast，只保留快速档。
   * 返回 undefined 表示不限制。
   */
  budgetExhausted?: () => boolean;
}

/**
 * 可以换下一个候选重试的错误：
 * - 网络错误、超时、被抢占（status 为 undefined）；
 * - 429 限流、5xx；
 * - 401/402/403：该来源的 Key 失效、余额不足或无权限，属于来源本身的问题，换一个来源就可能成功。
 * 400/404/413/422 等说明请求本身有问题，换来源也无济于事，直接返回给调用方。
 */
function isRetryable(status: number | undefined): boolean {
  return (
    status === undefined ||
    status === 401 ||
    status === 402 ||
    status === 403 ||
    status === 429 ||
    status >= 500
  );
}

/** 来源级故障：需要在一段时间内避开该来源。 */
function isProviderFault(status: number | undefined): boolean {
  return (
    status === undefined || status === 401 || status === 402 || status === 403 || status >= 500
  );
}

/**
 * 模型网关：OpenAI 兼容的 /v1/chat/completions 代理。
 * 所有引擎的模型都指向这里，因此隐私规则与路由对任何引擎都生效，引擎无法绕过。
 */
export class ModelGateway {
  /** 嵌入模型 ID → 在此时间前不再尝试（来源返回模型不存在） */
  private readonly missingEmbeddingModels = new Map<string, number>();

  constructor(
    private readonly registry: ModelRegistry,
    private readonly guard: PrivacyGuard,
    private readonly audit: AuditRepo,
    private readonly logger: Logger,
    private readonly options: GatewayOptions,
  ) {}

  /** 引擎可见的虚拟模型列表（OpenAI /v1/models 格式）。 */
  listModels(): { object: 'list'; data: Array<{ id: string; object: 'model'; owned_by: string }> } {
    return {
      object: 'list',
      data: Object.keys(this.registry.config.aliases).map((id) => ({
        id,
        object: 'model',
        owned_by: 'hearth',
      })),
    };
  }

  async chatCompletions(
    caller: Caller,
    body: ChatRequestBody,
    opts: { priority: Priority; signal: AbortSignal },
  ): Promise<GatewayResponse> {
    if (!Array.isArray(body.messages) || body.messages.length === 0) {
      throw new HearthError('invalid_request', 'messages 不能为空', 400);
    }
    const alias = this.resolveAlias(body.model);
    const inspection = this.guard.inspect(body.messages);
    const { messages, redactions } = this.guard.redactSecrets(body.messages);

    const decision = route(this.registry, {
      alias,
      sensitivity: inspection.sensitivity,
      needsTools: Array.isArray(body.tools) && body.tools.length > 0,
      needsVision: hasImageInput(body.messages),
      localOnly: this.options.localOnly(),
    });

    const auditBase = {
      householdId: caller.householdId,
      memberId: caller.memberId,
      actor: caller.engineId ? `engine:${caller.engineId}` : `member:${caller.memberId}`,
      action: 'llm.request',
      sensitivity: inspection.sensitivity,
    };

    if (decision.candidates.length === 0) {
      this.audit.write({
        ...auditBase,
        decision: 'deny',
        target: alias,
        detail: { reasons: inspection.reasons, excluded: decision.excluded, redactions },
      });
      const privateBlocked = inspection.sensitivity !== 'public';
      throw new HearthError(
        'no_model_available',
        privateBlocked
          ? '这个请求包含个人信息，只能由家里或手机上的模型处理，但它们目前都不可用。请检查家里的模型电脑是否开机'
          : '当前没有可用的模型，请检查模型配置和网络',
        503,
      );
    }

    const errors: Array<{ model: string; error: string }> = [];
    for (const candidate of decision.candidates) {
      if (opts.signal.aborted) throw new HearthError('aborted', '请求已取消', 499);
      const { provider } = candidate;

      // 已知不可用：配置了网络唤醒就先唤醒并跳过（开机需要时间）；否则仍尝试一次，健康状态可能已过时
      if (provider.state.healthy === false && (await this.registry.wakeIfConfigured(provider))) {
        errors.push({ model: candidate.model.id, error: '已发送唤醒包，模型电脑正在开机' });
        continue;
      }

      const started = Date.now();
      const slot = await provider.queue.acquire(opts.priority, opts.signal);
      let handedOff = false;
      try {
        // 同一提供方：瞬时错误（限流 / 超时 / 5xx / 网络）重试 1 次，再换备用提供方（需求 11.5）
        const res = await withSameProviderRetry(
          async () => {
            const r = await this.callUpstream(candidate, body, messages, opts.signal, slot.preempted);
            if (!r.ok && isRetryable(r.status)) {
              const text = await r.text().catch(() => '');
              throw Object.assign(new Error(`上游返回 HTTP ${r.status}：${text.slice(0, 200)}`), {
                status: r.status,
              });
            }
            return r;
          },
          {
            // 被抢占时不原地重试（让出给更高优先级的请求）
            isAborted: () => opts.signal.aborted || slot.preempted.aborted,
            onRetry: ({ attempt, status }) =>
              this.logger.warn(
                { provider: provider.config.id, attempt, status },
                '模型调用失败，同一来源重试一次',
              ),
          },
        );
        this.registry.markHealthy(provider);

        const routeInfo = {
          provider: provider.config.id,
          model: candidate.model.id,
          zone: provider.effectiveZone,
          sensitivity: inspection.sensitivity,
        };
        const finish = (usage: Usage | undefined, outcome: string): void => {
          if (usage && (outcome === 'ok' || outcome === 'cancelled')) {
            try {
              this.options.onUsage?.({
                caller,
                alias,
                modelId: candidate.model.id,
                promptTokens: usage.prompt_tokens ?? 0,
                outputTokens: usage.completion_tokens ?? 0,
              });
            } catch (err) {
              this.logger.warn({ err: errorMessage(err) }, '记录模型用量失败');
            }
          }
          this.audit.write({
            ...auditBase,
            decision: outcome,
            target: alias,
            zone: provider.effectiveZone,
            provider: provider.config.id,
            model: candidate.model.id,
            tokensIn: usage?.prompt_tokens,
            tokensOut: usage?.completion_tokens,
            durationMs: Date.now() - started,
            detail: {
              status: res.status,
              reasons: inspection.reasons,
              redactions,
              priority: opts.priority,
              ...(errors.length > 0 ? { fallbackFrom: errors } : {}),
            },
          });
        };

        const headers = {
          'content-type': res.headers.get('content-type') ?? 'application/json',
          'x-hearth-provider': routeInfo.provider,
          'x-hearth-model': routeInfo.model,
          'x-hearth-zone': routeInfo.zone,
          'x-hearth-sensitivity': routeInfo.sensitivity,
        };

        if (body.stream === true && res.body && res.ok) {
          handedOff = true;
          return {
            status: res.status,
            headers,
            body: tapStream(res.body, (usage, outcome) => {
              slot.release();
              finish(usage, outcome);
            }),
            route: routeInfo,
          };
        }

        const text = await res.text();
        finish(res.ok ? extractUsage(text) : undefined, res.ok ? 'ok' : 'upstream_error');
        return { status: res.status, headers, body: text, route: routeInfo };
      } catch (err) {
        if (opts.signal.aborted)
          throw new HearthError('aborted', '请求已取消', 499, { cause: err });
        const status = (err as { status?: number }).status;
        if (slot.preempted.aborted) {
          errors.push({ model: candidate.model.id, error: 'preempted' });
        } else {
          errors.push({ model: candidate.model.id, error: errorMessage(err) });
          if (isProviderFault(status)) this.registry.markUnhealthy(provider, err);
        }
        this.logger.warn(
          { provider: provider.config.id, err: errorMessage(err) },
          '模型调用失败，尝试下一个候选',
        );
      } finally {
        if (!handedOff) slot.release();
      }
    }

    this.audit.write({
      ...auditBase,
      decision: 'error',
      target: alias,
      detail: { reasons: inspection.reasons, errors, redactions },
    });
    throw new HearthError('all_models_failed', '所有可用模型都调用失败，请稍后再试', 502);
  }

  /**
   * 文本向量（OpenAI /v1/embeddings）：用于语义记忆。
   * 按 caps.embedding 选模型；记忆内容一律按 private 处理，只走允许处理个人数据的来源。
   * 返回 undefined 表示没有可用的嵌入模型（调用方退化为关键词检索）。
   */
  async embeddings(
    caller: Caller,
    input: string,
    signal: AbortSignal,
  ): Promise<{ model: string; vector: number[] } | undefined> {
    const localOnly = this.options.localOnly();
    for (const model of this.registry.models.values()) {
      if (!model.caps.embedding) continue;
      // 模型在来源处不存在（404/400）：一小时内不再尝试，避免每条记忆都请求一次并刷警告
      const missingUntil = this.missingEmbeddingModels.get(model.id);
      if (missingUntil !== undefined && missingUntil > Date.now()) continue;
      const provider = this.registry.providers.get(model.provider);
      if (!provider || !this.registry.isAvailable(provider)) continue;
      const zone = provider.effectiveZone;
      if (localOnly && zone !== 'home' && zone !== 'device') continue;
      if (zone !== 'home' && zone !== 'device' && !provider.config.allowPrivate) continue;
      if (this.registry.overBudget(provider)) continue;

      const started = Date.now();
      const headers: Record<string, string> = { 'content-type': 'application/json' };
      if (provider.apiKey) headers['authorization'] = `Bearer ${provider.apiKey}`;
      try {
        const res = await fetch(joinUrl(provider.config.baseUrl, 'embeddings'), {
          method: 'POST',
          headers,
          body: JSON.stringify({
            model: model.name,
            input: input.slice(0, 2000),
            ...model.extraBody,
          }),
          signal: AbortSignal.any([signal, AbortSignal.timeout(30_000)]),
        });
        if (!res.ok) throw Object.assign(new Error(`HTTP ${res.status}`), { status: res.status });
        const body = (await res.json()) as {
          data?: Array<{ embedding?: number[] }>;
          usage?: { prompt_tokens?: number };
        };
        const vector = body.data?.[0]?.embedding;
        if (!Array.isArray(vector) || vector.length === 0) throw new Error('空向量');
        this.audit.write({
          householdId: caller.householdId,
          memberId: caller.memberId,
          actor: caller.engineId ? `engine:${caller.engineId}` : `member:${caller.memberId}`,
          action: 'llm.embedding',
          sensitivity: 'private',
          decision: 'ok',
          zone,
          provider: provider.config.id,
          model: model.id,
          tokensIn: body.usage?.prompt_tokens,
          durationMs: Date.now() - started,
        });
        return { model: model.id, vector };
      } catch (err) {
        if (signal.aborted) return undefined;
        const status = (err as { status?: number }).status;
        if (isProviderFault(status)) this.registry.markUnhealthy(provider, err);
        if (status === 404 || status === 400) {
          this.missingEmbeddingModels.set(model.id, Date.now() + 3_600_000);
          this.logger.warn(
            { provider: provider.config.id, model: model.id, err: errorMessage(err) },
            '向量模型在来源处不可用，1 小时内不再尝试（记忆检索退回关键词）',
          );
          continue;
        }
        this.logger.warn({ provider: provider.config.id, err: errorMessage(err) }, '向量计算失败');
      }
    }
    return undefined;
  }

  /** 第一个声明了嵌入能力的模型 ID（用于判断向量是否需要重建）。 */
  embeddingModelId(): string | undefined {
    for (const m of this.registry.models.values()) if (m.caps.embedding) return m.id;
    return undefined;
  }

  private resolveAlias(requested: string | undefined): string {
    const aliases = this.registry.config.aliases;
    // 预算用完：深度思考档降级为快速档（需求 18.4）
    if (requested === 'hearth-think' && this.options.budgetExhausted?.() && 'hearth-fast' in aliases) {
      return 'hearth-fast';
    }
    if (requested && requested in aliases) return requested;
    // 引擎传入非虚拟模型名时，统一走默认别名，避免引擎通过模型名绕过路由
    return this.registry.config.defaultAlias;
  }

  private async callUpstream(
    candidate: Candidate,
    original: ChatRequestBody,
    messages: ChatMessage[],
    callerSignal: AbortSignal,
    preempted: AbortSignal,
  ): Promise<Response> {
    const { provider, model } = candidate;
    const payload: Record<string, unknown> = {
      ...model.extraBody,
      ...original,
      model: model.name,
      messages,
    };
    if (original.stream === true) {
      // 要求上游在最后一个数据块中返回 token 用量，用于审计与预算
      payload['stream_options'] = {
        ...(original['stream_options'] as object | undefined),
        include_usage: true,
      };
    }
    const headers: Record<string, string> = { 'content-type': 'application/json' };
    if (provider.apiKey) headers['authorization'] = `Bearer ${provider.apiKey}`;

    return fetch(joinUrl(provider.config.baseUrl, 'chat/completions'), {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal: AbortSignal.any([
        callerSignal,
        preempted,
        AbortSignal.timeout(provider.config.timeoutMs),
      ]),
    });
  }
}

interface Usage {
  prompt_tokens?: number;
  completion_tokens?: number;
}

function extractUsage(json: string): Usage | undefined {
  try {
    const parsed = JSON.parse(json) as { usage?: Usage };
    return parsed.usage;
  } catch {
    return undefined;
  }
}

/**
 * 透传 SSE 流，同时从 `data:` 行中提取 usage。流结束、出错或被取消时回调一次。
 */
function tapStream(
  upstream: ReadableStream<Uint8Array>,
  onDone: (usage: Usage | undefined, outcome: 'ok' | 'stream_error' | 'cancelled') => void,
): ReadableStream<Uint8Array> {
  const decoder = new TextDecoder();
  let buffer = '';
  let usage: Usage | undefined;
  let done = false;
  const finish = (outcome: 'ok' | 'stream_error' | 'cancelled') => {
    if (done) return;
    done = true;
    onDone(usage, outcome);
  };
  const scan = (chunk: string) => {
    buffer += chunk;
    let nl: number;
    while ((nl = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, nl).trim();
      buffer = buffer.slice(nl + 1);
      if (!line.startsWith('data:')) continue;
      const data = line.slice(5).trim();
      if (data === '[DONE]' || data === '') continue;
      try {
        const parsed = JSON.parse(data) as { usage?: Usage | null };
        if (parsed.usage) usage = parsed.usage;
      } catch {
        // 非 JSON 数据块，忽略
      }
    }
  };

  const reader = upstream.getReader();
  return new ReadableStream<Uint8Array>({
    async pull(controller) {
      try {
        const { value, done: finished } = await reader.read();
        if (finished) {
          scan(decoder.decode());
          finish('ok');
          controller.close();
          return;
        }
        scan(decoder.decode(value, { stream: true }));
        controller.enqueue(value);
      } catch (err) {
        finish('stream_error');
        controller.error(err);
      }
    },
    async cancel(reason) {
      finish('cancelled');
      await reader.cancel(reason);
    },
  });
}
