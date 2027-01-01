import { FACT_DOMAINS, factInputSchema } from '@hearth/core';
import { zodToJsonSchema } from 'zod-to-json-schema';

/**
 * 事实层契约（E3-05）：六类实体的输入 schema + 六个完整度域。
 * 源在 packages/core/src/facts.ts；这里只做 JSON Schema 转换（zod-to-json-schema 依赖只装在 gateway，与 card/advice/vision 同款）。
 */
export function factsJsonSchema(): Record<string, unknown> {
  const input = zodToJsonSchema(factInputSchema, { $refStrategy: 'none' }) as Record<string, unknown>;
  delete input.$schema;
  return {
    $schema: 'https://json-schema.org/draft/2020-12/schema',
    title: 'FactInput',
    description: '事实层输入（六类实体）。由 scripts/gen-contracts.ts 从 packages/core/src/facts.ts 生成，请勿手改。',
    input,
    domains: FACT_DOMAINS,
  };
}
