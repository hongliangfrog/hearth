import { describe, expect, it } from 'vitest';
import type { HearthConfig } from '@hearth/core';
import type { ToolDef } from '@hearth/mcp-server';
import { engineToolAllowlist, toolWhitelistFilter } from '../src/routes/mcp.js';

/*
 * D3 降 token：外部引擎（dsh）的工具白名单过滤。
 * - 白名单来自配置（engines.providers.<id>.tools），不写死在代码里；
 * - 未配置 tools / 非引擎令牌 → 不过滤（全量暴露），保证 butler 与既有行为不受影响；
 * - 过滤器只放行白名单内的工具名。
 */

// engineToolAllowlist 只读到 engines.providers，其余字段用不到的以断言绕过
const cfg = (providers: Record<string, unknown>) =>
  ({ engines: { providers } }) as unknown as HearthConfig;
const tool = (name: string) => ({ name }) as ToolDef;

describe('引擎工具白名单（D3）', () => {
  it('engineId 为 null（非引擎令牌）不过滤', () => {
    expect(
      engineToolAllowlist(cfg({ dsh: { kind: 'dsh', tools: ['web_search'] } }), null),
    ).toBeUndefined();
  });

  it('provider 不存在返回 undefined', () => {
    expect(engineToolAllowlist(cfg({ butler: { kind: 'native' } }), 'nope')).toBeUndefined();
  });

  it('provider 无 tools 字段返回 undefined（全量暴露）', () => {
    expect(engineToolAllowlist(cfg({ butler: { kind: 'native' } }), 'butler')).toBeUndefined();
  });

  it('provider 有 tools 返回白名单', () => {
    expect(
      engineToolAllowlist(
        cfg({ dsh: { kind: 'dsh', tools: ['web_search', 'memory_save'] } }),
        'dsh',
      ),
    ).toEqual(['web_search', 'memory_save']);
  });

  it('toolWhitelistFilter：未配置或空数组返回 undefined（不过滤）', () => {
    expect(toolWhitelistFilter(undefined)).toBeUndefined();
    expect(toolWhitelistFilter([])).toBeUndefined();
  });

  it('toolWhitelistFilter：只放行白名单内的工具名', () => {
    const f = toolWhitelistFilter(['web_search', 'memory_save']);
    expect(f).toBeDefined();
    expect(f?.(tool('web_search'))).toBe(true);
    expect(f?.(tool('memory_save'))).toBe(true);
    expect(f?.(tool('steward_note'))).toBe(false);
  });
});
