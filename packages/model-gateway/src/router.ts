import type { ModelConfig, Sensitivity } from '@hearth/core';
import type { ModelRegistry, ProviderRuntime } from './registry.js';
import { zoneAllows } from './registry.js';

export interface RouteRequest {
  alias: string;
  sensitivity: Sensitivity;
  needsTools: boolean;
  needsVision: boolean;
  /** 仅本地模式：只允许 home / device */
  localOnly: boolean;
}

export interface Candidate {
  model: ModelConfig;
  provider: ProviderRuntime;
}

export interface RouteResult {
  candidates: Candidate[];
  /** 被排除的模型及原因（写入审计，便于排查“为什么没走云端”） */
  excluded: Array<{ model: string; reason: string }>;
}

/**
 * 纯规则路由：不调用任何模型，结果可预测、可审计。
 * 1. 按别名的偏好顺序列出候选模型；
 * 2. 过滤：信任区（硬约束）→ 能力 → 预算 → 健康状态；
 * 3. 健康状态未知的排在已知健康之后，不可用的放在最后作为最后尝试（可能刚被唤醒）。
 */
export function route(registry: ModelRegistry, req: RouteRequest): RouteResult {
  const def = registry.config.aliases[req.alias];
  const excluded: RouteResult['excluded'] = [];
  if (!def) return { candidates: [], excluded: [{ model: req.alias, reason: 'unknown_alias' }] };

  const healthy: Candidate[] = [];
  const unknown: Candidate[] = [];
  const down: Candidate[] = [];

  for (const modelId of def.prefer) {
    const model = registry.models.get(modelId);
    const provider = model ? registry.providers.get(model.provider) : undefined;
    if (!model || !provider) {
      excluded.push({ model: modelId, reason: 'not_configured' });
      continue;
    }
    if (model.caps.embedding) {
      excluded.push({ model: modelId, reason: 'embedding_only' });
      continue;
    }
    const zone = provider.effectiveZone;
    if (req.localOnly && zone !== 'home' && zone !== 'device') {
      excluded.push({ model: modelId, reason: 'local_only' });
      continue;
    }
    if (!zoneAllows(zone, req.sensitivity) && !provider.config.allowPrivate) {
      excluded.push({ model: modelId, reason: `zone_${zone}_disallows_${req.sensitivity}` });
      continue;
    }
    if (req.needsTools && !model.caps.tools) {
      excluded.push({ model: modelId, reason: 'no_tool_support' });
      continue;
    }
    if (req.needsVision && !model.caps.vision) {
      excluded.push({ model: modelId, reason: 'no_vision_support' });
      continue;
    }
    if (registry.overBudget(provider)) {
      excluded.push({ model: modelId, reason: 'over_budget' });
      continue;
    }
    const bucket =
      provider.state.healthy === true ? healthy : provider.state.healthy === null ? unknown : down;
    bucket.push({ model, provider });
  }

  return { candidates: [...healthy, ...unknown, ...down], excluded };
}
