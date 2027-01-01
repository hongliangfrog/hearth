import { FIELD_SCHEMAS, IMAGE_TYPES, visionOutputSchema } from '@hearth/core';
import { zodToJsonSchema } from 'zod-to-json-schema';

/**
 * `vision.ts` 的外壳 schema + 8 类字段 schema → `contracts/vision/vision.schema.json`（E2b-02，设计 §4.3）。
 *
 * 与 card/advice 同一套做法：唯一真相源是 core 里的 zod schema，`zod-to-json-schema` 只装在 gateway，
 * `scripts/gen-contracts.ts` 调这一个函数生成产物。`envelope` 是模型直接输出的外层，
 * `fieldsByType` 按 8 类给出各自的字段结构，看图抽取按命中类型挑对应一份校验。
 */
export function visionJsonSchema(): Record<string, unknown> {
  const envelope = zodToJsonSchema(visionOutputSchema, { $refStrategy: 'none' }) as Record<string, unknown>;
  delete envelope.$schema;
  const fieldsByType: Record<string, unknown> = {};
  for (const t of IMAGE_TYPES) {
    const s = zodToJsonSchema(FIELD_SCHEMAS[t], { $refStrategy: 'none' }) as Record<string, unknown>;
    delete s.$schema;
    fieldsByType[t] = s;
  }
  return {
    $schema: 'https://json-schema.org/draft/2020-12/schema',
    title: 'VisionExtract',
    description:
      '手机图片的统一看图抽取结构（EVOLUTION_DESIGN §4.3）。envelope 先判类型，fieldsByType 给该类型的字段（金额单位元、日期 YYYY-MM-DD、号码只留后 4 位）。' +
      '由 scripts/gen-contracts.ts 从 packages/core/src/vision.ts 生成，请勿手改。',
    envelope,
    fieldsByType,
  };
}
