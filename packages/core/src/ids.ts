import { randomUUID } from 'node:crypto';

/** 生成带类型前缀的唯一 ID，例如 `mem_3f2c…`。前缀便于在日志和审计中识别对象类型。 */
export function newId(prefix: string): string {
  return `${prefix}_${randomUUID().replaceAll('-', '')}`;
}

export function nowIso(): string {
  return new Date().toISOString();
}
