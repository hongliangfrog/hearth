import type { ToolDef } from './tool.js';
import { verifierFor } from './verify.js';

/*
 * 工具元数据（需求 1.2、22.1）。
 *
 * contracts/tools/tools.json 是"工具定义的单一来源"：Kotlin 端据此生成校验（离线兜底），
 * 评测台据此检查用例引用的工具是否存在、参数是否合法。
 * 元数据从 ToolDef 推导：
 *   effects —— 这个工具会改变什么（读 / 写本地 / 写手机 / 对外）；
 *   risk    —— 沿用 ToolDef.risk；
 *   verify  —— 写后回读的方式（none / readback），见 verify.ts。
 * 参数的 JSON Schema 由 gateway（带 zod-to-json-schema 依赖）在导出时补上。
 */

export type ToolEffect = 'none' | 'local_write' | 'local_delete' | 'device' | 'external' | 'money_blocked';

export interface ToolMeta {
  name: string;
  title: string;
  domain: string;
  risk: ToolDef['risk'];
  external: boolean;
  reversible: boolean;
  effects: ToolEffect[];
  verify: 'none' | 'readback';
  /** 该工具的调用需要先有决策说明（与 requiresDecisionMemo 同一规则） */
  needsDecisionMemo: boolean;
}

/** 推导一个工具会产生的效果。导出供测试。 */
export function effectsOf(
  t: Pick<ToolDef, 'name' | 'risk' | 'external' | 'reversible' | 'domain'>,
): ToolEffect[] {
  if (t.domain === 'payment' || t.domain === 'transfer') return ['money_blocked'];
  if (t.risk === 'read') return ['none'];
  const out: ToolEffect[] = [];
  if (t.name.startsWith('device_')) out.push('device');
  if (t.risk === 'destructive' || !t.reversible) out.push('local_delete');
  else if (!t.name.startsWith('device_')) out.push('local_write');
  if (t.external) out.push('external');
  return out;
}

export function metaOf(t: ToolDef): ToolMeta {
  return {
    name: t.name,
    title: t.title,
    domain: t.domain,
    risk: t.risk,
    external: t.external,
    reversible: t.reversible,
    effects: effectsOf(t),
    verify: t.risk !== 'read' && verifierFor(t) ? 'readback' : 'none',
    needsDecisionMemo:
      t.risk !== 'read' &&
      t.name !== 'decision_memo' &&
      (t.name.startsWith('device_')
        ? /^device_(draft|open|ui_act)/.test(t.name)
        : t.external || !t.reversible || t.risk === 'destructive'),
  };
}

export interface ToolContract extends ToolMeta {
  description: string;
  /** JSON Schema：参数 */
  inputSchema: Record<string, unknown>;
}

/** 组合元数据与参数 Schema，按名字排序，保证输出稳定（便于 diff 与 CI 比对）。 */
export function buildToolContracts(
  tools: readonly ToolDef[],
  schemaOf: (t: ToolDef) => Record<string, unknown>,
): { version: 1; tools: ToolContract[] } {
  const list = [...tools]
    .sort((a, b) => a.name.localeCompare(b.name))
    .map((t): ToolContract => ({ ...metaOf(t), description: t.description, inputSchema: schemaOf(t) }));
  return { version: 1, tools: list };
}

/** 序列化（两空格缩进 + 末尾换行）。 */
export function stringifyToolContracts(
  tools: readonly ToolDef[],
  schemaOf: (t: ToolDef) => Record<string, unknown>,
): string {
  return `${JSON.stringify(buildToolContracts(tools, schemaOf), null, 2)}\n`;
}
