import { isP0, maskNumbers } from '@hearth/core';
import type { Logger } from '@hearth/core';
import type { LifeEvent, LifeEventInput, Scope, Store } from '@hearth/store';
import type { FactService } from '../facts/service.js';

/*
 * 统一入口 ingestLifeEvent（EVOLUTION_DESIGN §2.1）。
 * 信号、观察、图片、主人口述都先落 life_event：
 *   1. 服务端 P0 兜底（命中即丢弃并记审计 tier.p0_leak，这个数应为 0）；
 *   2. 按 (source, source_id) 去重，72 小时内按指纹跨来源合并；
 *   3. 对外接口不变，调用方照旧走自己的后续逻辑。
 */
export interface IngestDeps {
  store: Store;
  logger: Logger;
  facts?: FactService;
}

export type IngestOutcome =
  | { kind: 'dropped_p0' }
  | { kind: 'duplicate'; event: LifeEvent }
  | { kind: 'merged'; event: LifeEvent }
  | { kind: 'created'; event: LifeEvent };

export function ingestLifeEvent(deps: IngestDeps, scope: Scope, input: LifeEventInput): IngestOutcome {
  const text = `${input.title ?? ''}\n${input.body}`;
  if (isP0(text)) {
    deps.store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: 'system',
      action: 'tier.p0_leak',
      decision: 'deny',
      detail: { source: input.source },
    });
    return { kind: 'dropped_p0' };
  }
  const safe: LifeEventInput = {
    ...input,
    // 兜底：长数字打码（手机端应已处理；这里再保证一次）
    body: maskNumbers(input.body),
    title: input.title ? maskNumbers(input.title) : input.title,
  };
  const r = deps.store.lifeEvents.add(scope, safe);
  if (!r.created) return { kind: 'duplicate', event: r.event };
  if (r.merged) return { kind: 'merged', event: r.event };
  return { kind: 'created', event: r.event };
}

/** 信号路由用：把一批手机信号写进 life_event，并把规则抽取结果送进事实层。 */
export function recordSignalEvent(
  deps: IngestDeps,
  scope: Scope,
  s: { source: string; sourceId: string; sender?: string | null; title?: string | null; text: string; receivedAt: string },
  extraction?: { kind: string; fields: Record<string, unknown> },
): void {
  try {
    const p1 = s.source === 'notification_p1';
    const out = ingestLifeEvent(deps, scope, {
      source: s.source === 'notification_p1' ? 'notification' : s.source,
      sourceId: s.sourceId,
      tier: p1 ? 'P1' : 'P2',
      title: s.title ?? s.sender ?? null,
      body: s.text,
      // P1（聊天要点）规则抽不出东西，交给 LLM 补抽
      extractor: p1 ? 'llm' : 'rule',
      fields: extraction ? { kind: extraction.kind, ...extraction.fields } : {},
      occurredAt: s.receivedAt,
    });
    if (out.kind === 'created' && extraction && deps.facts) {
      deps.facts.fromRule(scope, extraction, {
        lifeEventId: out.event.id,
        label: `${s.source}:${s.sender ?? ''}`,
        receivedAt: s.receivedAt,
      });
      deps.store.lifeEvents.setStatus(scope, out.event.id, 'extracted');
    }
  } catch (err) {
    deps.logger.warn({ err: String(err) }, 'life_event 写入失败（不影响信号接入）');
  }
}
