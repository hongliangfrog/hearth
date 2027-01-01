import type {
  Logger,
  ModelConfig,
  ModelsConfig,
  ProviderConfig,
  Sensitivity,
  Zone,
} from '@hearth/core';
import { errorMessage, resolveSecret } from '@hearth/core';
import type { AuditRepo } from '@hearth/store';
import { ProviderQueue } from './scheduler.js';
import { sendMagicPacket } from './wol.js';

export interface ProviderState {
  healthy: boolean | null; // null：尚未探测
  lastCheckedAt: string | null;
  lastError: string | null;
  lastWakeAt: number | null;
  /** 最近一次被标记为不可用的时间（毫秒） */
  unhealthySince: number | null;
}

/** 调用失败后，至少在这段时间内不因健康探测成功而恢复 */
const UNHEALTHY_HOLD_MS = 5 * 60 * 1000;

export interface ProviderRuntime {
  config: ProviderConfig;
  apiKey: string | undefined;
  /** 用于敏感度判定的有效信任区 */
  effectiveZone: Zone;
  queue: ProviderQueue;
  state: ProviderState;
}

export interface ProviderSnapshot {
  id: string;
  zone: Zone;
  effectiveZone: Zone;
  healthy: boolean | null;
  lastCheckedAt: string | null;
  lastError: string | null;
  queue: ProviderQueue['stats'];
  overBudget: boolean;
}

const WAKE_COOLDOWN_MS = 5 * 60 * 1000;
const HEALTH_TIMEOUT_MS = 5_000;
/** 完成探测放宽到 60s：本地模型冷加载（模型从磁盘进显存/内存）可能要几十秒 */
const PROBE_TIMEOUT_MS = 60_000;

/**
 * 信任区是否允许承载该敏感级别的内容。
 * secret 内容在进入路由前已打码，但原始请求仍然包含个人信息，按 private 处理。
 */
export function zoneAllows(zone: Zone, sensitivity: Sensitivity): boolean {
  if (sensitivity === 'public') return true;
  return zone === 'home' || zone === 'device';
}

/** 模型来源注册表：健康检查、预算、网络唤醒。 */
export class ModelRegistry {
  readonly providers = new Map<string, ProviderRuntime>();
  readonly models = new Map<string, ModelConfig>();
  private timer: NodeJS.Timeout | undefined;

  constructor(
    readonly config: ModelsConfig,
    private readonly audit: AuditRepo,
    private readonly logger: Logger,
  ) {
    for (const p of config.providers) {
      this.providers.set(p.id, {
        config: p,
        apiKey: resolveSecret(p.apiKeyRef),
        effectiveZone: p.zone === 'self_remote' ? (p.trustedAsHome ? 'home' : 'cloud') : p.zone,
        queue: new ProviderQueue(p.concurrency),
        state: {
          healthy: null,
          lastCheckedAt: null,
          lastError: null,
          lastWakeAt: null,
          unhealthySince: null,
        },
      });
    }
    for (const m of config.models) this.models.set(m.id, m);
  }

  startHealthChecks(intervalMs = 30_000): void {
    void this.checkAll();
    this.timer = setInterval(() => void this.checkAll(), intervalMs);
    this.timer.unref();
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer);
  }

  async checkAll(): Promise<void> {
    await Promise.all([...this.providers.values()].map((p) => this.check(p)));
  }

  /**
   * 探测 GET {baseUrl}/models。OpenAI 兼容服务（Ollama、vLLM、llama.cpp、LM Studio）都提供该接口。
   * 注意：/models 可用不代表能生成（例如余额不足）。实际调用中出现来源级故障时会标记为不可用，
   * 并在 UNHEALTHY_HOLD_MS 内不因探测成功而恢复，避免每次请求都先撞一次失败的来源。
   */
  async check(p: ProviderRuntime): Promise<void> {
    const headers: Record<string, string> = {};
    if (p.apiKey) headers['authorization'] = `Bearer ${p.apiKey}`;
    try {
      const res = await fetch(joinUrl(p.config.baseUrl, 'models'), {
        headers,
        signal: AbortSignal.timeout(HEALTH_TIMEOUT_MS),
      });
      if (res.status >= 500) throw new Error(`HTTP ${res.status}`);
      await res.body?.cancel();
      const since = p.state.unhealthySince;
      if (p.state.healthy === false && since !== null && Date.now() - since < UNHEALTHY_HOLD_MS)
        return;
      this.markHealthy(p);
    } catch (err) {
      this.markUnhealthy(p, err);
    }
  }

  markHealthy(p: ProviderRuntime): void {
    if (p.state.healthy === false) this.logger.info({ provider: p.config.id }, '模型来源恢复可用');
    p.state = {
      ...p.state,
      healthy: true,
      lastError: null,
      unhealthySince: null,
      lastCheckedAt: new Date().toISOString(),
    };
  }

  /**
   * 真实完成探测（doctor 用）：GET /models 可用不代表能生成——云厂商套餐未购买（403）、
   * 余额不足（402）都只在做实际调用时暴露。发起一次 1 token 的最小调用，不影响健康状态。
   */
  async probeCompletion(
    p: ProviderRuntime,
    modelName: string,
  ): Promise<{ ok: boolean; detail: string }> {
    const headers: Record<string, string> = { 'content-type': 'application/json' };
    if (p.apiKey) headers['authorization'] = `Bearer ${p.apiKey}`;
    try {
      const res = await fetch(joinUrl(p.config.baseUrl, 'chat/completions'), {
        method: 'POST',
        headers,
        body: JSON.stringify({
          model: modelName,
          messages: [{ role: 'user', content: 'hi' }],
          max_tokens: 1,
          temperature: 0,
        }),
        signal: AbortSignal.timeout(PROBE_TIMEOUT_MS),
      });
      if (res.ok) {
        await res.body?.cancel();
        return { ok: true, detail: '能正常生成' };
      }
      const body = (await res.text().catch(() => '')).replace(/\s+/g, ' ').slice(0, 160);
      return { ok: false, detail: `HTTP ${res.status}：${body || '调用被拒绝'}` };
    } catch (err) {
      return { ok: false, detail: errorMessage(err) };
    }
  }

  markUnhealthy(p: ProviderRuntime, err: unknown): void {
    if (p.state.healthy !== false) {
      this.logger.warn({ provider: p.config.id, err: errorMessage(err) }, '模型来源不可用');
    }
    p.state = {
      ...p.state,
      healthy: false,
      lastError: errorMessage(err),
      unhealthySince: p.state.healthy === false ? p.state.unhealthySince : Date.now(),
      lastCheckedAt: new Date().toISOString(),
    };
  }

  /** 来源当前是否可用：未探测过的视为可用（首次请求时再判断）。 */
  isAvailable(p: ProviderRuntime): boolean {
    return p.state.healthy !== false;
  }

  /** 月度 token 预算是否已用尽。 */
  overBudget(p: ProviderRuntime, now = new Date()): boolean {
    const budget = p.config.monthlyTokenBudget;
    if (budget === undefined) return false;
    const monthStart = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), 1));
    return this.audit.tokensUsedSince(p.config.id, monthStart) >= budget;
  }

  /** 来源不可用且配置了网络唤醒时，发送唤醒包（5 分钟内最多一次）。 */
  async wakeIfConfigured(p: ProviderRuntime): Promise<boolean> {
    const wol = p.config.wakeOnLan;
    if (!wol) return false;
    const now = Date.now();
    if (p.state.lastWakeAt !== null && now - p.state.lastWakeAt < WAKE_COOLDOWN_MS) return false;
    p.state = { ...p.state, lastWakeAt: now };
    try {
      await sendMagicPacket(wol.mac, wol.broadcast, wol.port);
      this.logger.info({ provider: p.config.id }, '已发送网络唤醒包');
      return true;
    } catch (err) {
      this.logger.warn({ provider: p.config.id, err: errorMessage(err) }, '网络唤醒失败');
      return false;
    }
  }

  snapshot(): ProviderSnapshot[] {
    return [...this.providers.values()].map((p) => ({
      id: p.config.id,
      zone: p.config.zone,
      effectiveZone: p.effectiveZone,
      healthy: p.state.healthy,
      lastCheckedAt: p.state.lastCheckedAt,
      lastError: p.state.lastError,
      queue: p.queue.stats,
      overBudget: this.overBudget(p),
    }));
  }
}

export function joinUrl(base: string, path: string): string {
  return `${base.replace(/\/+$/, '')}/${path.replace(/^\/+/, '')}`;
}
