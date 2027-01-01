import { describe, expect, it } from 'vitest';
import { deviceAgentAllows } from '../src/routes/agent.js';

/*
 * 手机直连的工具白名单（docs/shengji/UPGRADE_REQUIREMENTS.md C-4）：
 * 主人同意了 all 也只下发「读类 + 家里系统内的写」；对外操作类工具只在
 * 家里网关模式出现（那里有完整审计、守门员与硬规则）。
 */

const tool = (risk: 'read' | 'write', external: boolean) => ({ risk, external });

describe('手机直连工具白名单（C-4）', () => {
  it('off / chat：不下发任何工具', () => {
    expect(deviceAgentAllows('off', tool('read', false))).toBe(false);
    expect(deviceAgentAllows('chat', tool('read', false))).toBe(false);
  });

  it('read：只读工具可用，写工具不可用（无论是否对外）', () => {
    expect(deviceAgentAllows('read', tool('read', true))).toBe(true);
    expect(deviceAgentAllows('read', tool('write', false))).toBe(false);
  });

  it('all：可撤销的本地写可用', () => {
    expect(deviceAgentAllows('all', tool('write', false))).toBe(true);
    expect(deviceAgentAllows('all', tool('read', false))).toBe(true);
  });

  it('all：对外操作类（external 写）不可见', () => {
    // 例如 family_remind（发消息给家人）、web 类写操作
    expect(deviceAgentAllows('all', tool('write', true))).toBe(false);
    // 只读的外部工具（查天气、查网页）保留：它们不影响家庭之外
    expect(deviceAgentAllows('all', tool('read', true))).toBe(true);
  });
});
