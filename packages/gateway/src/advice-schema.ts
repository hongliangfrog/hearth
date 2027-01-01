import { adviceInputSchema } from '@hearth/core';
import { zodToJsonSchema } from 'zod-to-json-schema';

/**
 * `adviceInputSchema` → JSON Schema，写进 `contracts/advice/advice.schema.json`（R06 M7，SPEC §13.2）。
 *
 * 与 cardJsonSchema 同一套做法：唯一真相源是 core 里的 zod schema，`zod-to-json-schema` 只在 gateway，
 * `scripts/gen-contracts.ts` 调这一个函数生成产物。`$refStrategy: 'none'` 让 Android 手写 DTO 更好对照。
 */
export function adviceJsonSchema(): Record<string, unknown> {
  const generated = zodToJsonSchema(adviceInputSchema, { $refStrategy: 'none' }) as Record<
    string,
    unknown
  >;
  delete generated.$schema;
  return {
    $schema: 'https://json-schema.org/draft/2020-12/schema',
    title: 'AdviceInput',
    description:
      '引擎在"专家建议"会话里通过 advice_publish 提交的一份跨学科建议（R06 §13）。由 ' +
      'scripts/gen-contracts.ts 从 packages/core/src/advice.ts 生成，请勿手改。' +
      '落库后 Hearth 会补上 version/disciplines/createdAt/sourceEngine（regulated 视角再加 disclaimer）。',
    ...generated,
  };
}
