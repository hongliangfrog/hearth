import { isAbsolute, resolve } from 'node:path';
import type { EngineProviderConfig, Logger } from '@hearth/core';
import { HearthError, resolveSecret } from '@hearth/core';
import { DshEngine } from './adapters/dsh.js';
import { NativeEngine } from './adapters/native.js';
import type { NativeEngineOptions } from './adapters/native.js';
import { OpenAiCompatibleEngine } from './adapters/openai-compatible.js';
import { OpenDotsEngine } from './adapters/opendots.js';
import type { AgentEngine } from './types.js';

export interface EngineRegistryOptions {
  providers: Record<string, EngineProviderConfig>;
  defaultEngine: string;
  fallback?: string;
  hearthModelGatewayUrl: string;
  hearthMcpUrl: string;
  logger: Logger;
  /** 配置目录：解析引擎配置里的相对路径（dsh 的 cwd / home） */
  configDir?: string;
  /** 内置引擎的依赖（模型网关、工具执行管线）。配置了 native 引擎时必须提供 */
  native?: Pick<
    NativeEngineOptions,
    'llm' | 'tools' | 'execute' | 'now' | 'persona' | 'personaSpec'
  >;
  /**
   * 引擎报“会话不存在”时清掉会话映射（需求 2.3）。按引擎 ID + Hearth conversationId 上报，
   * 由启动代码接 store.engineSessions，注册表自己不认识数据库。
   */
  onSessionLost?: (engineId: string, conversationId: string) => void;
  /**
   * 会话重建（D1）：适配器换了一个新 dsh key，按 (engineId, conversationId, newSessionId)
   * 上报，启动代码把它写入 engine_session 列，下一轮用新 key 续接。
   */
  onSessionRebuilt?: (engineId: string, conversationId: string, newSessionId: string) => void;
}

/** 引擎注册表：按配置创建适配器，选择新会话使用的引擎。 */
export class EngineRegistry {
  private readonly engines = new Map<string, AgentEngine>();

  constructor(private readonly options: EngineRegistryOptions) {
    for (const [id, cfg] of Object.entries(options.providers)) {
      this.engines.set(id, createEngine(id, cfg, options));
    }
  }

  get(id: string): AgentEngine {
    const engine = this.engines.get(id);
    if (!engine) throw new HearthError('unknown_engine', `未配置的引擎：${id}`, 400);
    return engine;
  }

  has(id: string): boolean {
    return this.engines.has(id);
  }

  list(): AgentEngine[] {
    return [...this.engines.values()];
  }

  /** 停止所有常驻的引擎子进程（DeepSeek Harness）。 */
  stopAll(): void {
    for (const e of this.engines.values()) if (e instanceof DshEngine) e.stop();
  }

  /**
   * 为新会话选择引擎：显式指定 > 运行时默认 > 配置默认；
   * 默认引擎不健康且配置了备用引擎时，使用备用引擎。
   */
  async pickForNewConversation(
    requested: string | undefined,
    runtimeDefault: string | undefined,
  ): Promise<AgentEngine> {
    if (requested) return this.get(requested);
    const primaryId =
      runtimeDefault && this.has(runtimeDefault) ? runtimeDefault : this.options.defaultEngine;
    const primary = this.get(primaryId);
    const fallbackId = this.options.fallback;
    if (!fallbackId || fallbackId === primaryId) return primary;
    const health = await primary.health();
    if (health.ok) return primary;
    this.options.logger.warn(
      { primary: primaryId, fallback: fallbackId },
      '默认引擎不可用，新会话使用备用引擎',
    );
    return this.get(fallbackId);
  }
}

function createEngine(
  id: string,
  cfg: EngineProviderConfig,
  options: EngineRegistryOptions,
): AgentEngine {
  switch (cfg.kind) {
    case 'native':
      if (!options.native)
        throw new HearthError('engine_misconfigured', `内置引擎 ${id} 缺少运行依赖`);
      return new NativeEngine({
        id,
        alias: cfg.model,
        maxToolRounds: cfg.maxToolRounds,
        timeoutMs: cfg.timeoutMs,
        logger: options.logger,
        ...options.native,
      });
    case 'openai_compatible':
      return new OpenAiCompatibleEngine({
        id,
        baseUrl: cfg.baseUrl,
        apiKey: resolveSecret(cfg.apiKeyRef),
        model: cfg.model,
        timeoutMs: cfg.timeoutMs,
        hearthModelGatewayUrl: options.hearthModelGatewayUrl,
        hearthMcpUrl: options.hearthMcpUrl,
        logger: options.logger,
      });
    case 'opendots':
      return new OpenDotsEngine({
        id,
        baseUrl: cfg.baseUrl,
        runtimePath: cfg.runtimePath,
        dot: cfg.dot,
        apiKey: resolveSecret(cfg.apiKeyRef),
        timeoutMs: cfg.timeoutMs,
        maxHistoryMessages: cfg.maxHistoryMessages,
        logger: options.logger,
        hearthModelGatewayUrl: options.hearthModelGatewayUrl,
        hearthMcpUrl: options.hearthMcpUrl,
        onSessionLost: options.onSessionLost
          ? (conversationId: string) => options.onSessionLost?.(id, conversationId)
          : undefined,
        onSessionRebuilt: options.onSessionRebuilt
          ? (conversationId: string, newThreadId: string) =>
              options.onSessionRebuilt?.(id, conversationId, newThreadId)
          : undefined,
      });
    case 'dsh': {
      const base = options.configDir ?? process.cwd();
      const abs = (p: string) => (isAbsolute(p) ? p : resolve(base, p));
      const env: Record<string, string> = {};
      for (const [k, v] of Object.entries(cfg.env)) {
        // env:NAME / vault:NAME 为密钥引用；其余按字面量
        const value = /^(env|vault):[A-Za-z_][A-Za-z0-9_]*$/.test(v) ? resolveSecret(v) : v;
        if (value !== undefined) env[k] = value;
      }
      return new DshEngine({
        id,
        command: cfg.command,
        profile: cfg.profile,
        args: cfg.args,
        cwd: abs(cfg.cwd),
        home: cfg.home ? abs(cfg.home) : undefined,
        provider: cfg.provider,
        model: cfg.model,
        reasoningEffort: cfg.reasoningEffort,
        maxTokens: cfg.maxTokens,
        env,
        timeoutMs: cfg.timeoutMs,
        logger: options.logger,
        hearthMcpUrl: options.hearthMcpUrl,
        onSessionLost: options.onSessionLost
          ? (conversationId: string) => options.onSessionLost?.(id, conversationId)
          : undefined,
        onSessionRebuilt: options.onSessionRebuilt
          ? (conversationId: string, newSessionId: string) =>
              options.onSessionRebuilt?.(id, conversationId, newSessionId)
          : undefined,
      });
    }
  }
}
