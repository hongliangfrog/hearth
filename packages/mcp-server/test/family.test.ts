import { describe, expect, it } from 'vitest';
import { findMember } from '../src/tools/reminder.js';

const members = [
  { id: 'm1', name: '我' },
  { id: 'm2', name: '老婆' },
  { id: 'm3', name: '儿子小明' },
];

describe('按称呼找家人', () => {
  it('精确匹配与去掉“我的”', () => {
    expect(findMember(members, '老婆')?.id).toBe('m2');
    expect(findMember(members, '我老婆')?.id).toBe('m2');
    expect(findMember(members, '我的老婆')?.id).toBe('m2');
  });

  it('包含匹配', () => {
    expect(findMember(members, '儿子')?.id).toBe('m3');
    expect(findMember(members, '小明')?.id).toBe('m3');
  });

  it('找不到返回 undefined', () => {
    expect(findMember(members, '外婆')).toBeUndefined();
    expect(findMember(members, '')).toBeUndefined();
  });
});
