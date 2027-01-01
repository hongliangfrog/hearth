import { cardInputSchema } from '@hearth/core';
import { zodToJsonSchema } from 'zod-to-json-schema';

/**
 * `cardInputSchema` → JSON Schema，写进 `contracts/cards/card.schema.json`。
 *
 * 为什么这个函数在 gateway：唯一真相源是 core 里的 zod schema（SPEC §3.1），但
 * `zod-to-json-schema` 只装在 gateway。core 不引它（不新增依赖），
 * `scripts/gen-contracts.ts` 也不直接 import 它，只调这里导出的一个函数。
 *
 * `$refStrategy: 'none'` 是为了让产物里不出现 `$defs`/`$ref`：Android 那边是手写
 * Kotlin DTO + 样例对拍，扁平一点的 schema 更好对照。
 */
export function cardJsonSchema(): Record<string, unknown> {
  const generated = zodToJsonSchema(cardInputSchema, { $refStrategy: 'none' }) as Record<
    string,
    unknown
  >;
  delete generated.$schema; // 自己声明版本，不用 zod-to-json-schema 的 draft-07 默认值
  return {
    $schema: 'https://json-schema.org/draft/2020-12/schema',
    title: 'CardInput',
    description:
      '引擎递交给 Hearth 的一张卡片（R06 §3）。由 scripts/gen-contracts.ts 从 ' +
      'packages/core/src/card.ts 生成，请勿手改。落库后 Hearth 会补上 v/id/createdAt/status。',
    ...generated,
  };
}
