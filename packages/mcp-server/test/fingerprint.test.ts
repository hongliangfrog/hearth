import { describe, expect, it } from 'vitest';
import { fingerprint } from '../src/server.js';

describe('fingerprint', () => {
  it('键顺序不同、内容相同 → 指纹相同', () => {
    expect(fingerprint({ a: 1, b: { c: 2, d: 3 } })).toBe(fingerprint({ b: { d: 3, c: 2 }, a: 1 }));
  });

  it('内容不同 → 指纹不同', () => {
    expect(fingerprint({ title: '交物业费' })).not.toBe(fingerprint({ title: '交水费' }));
  });

  it('空参数稳定', () => {
    expect(fingerprint(undefined)).toBe(fingerprint({}));
  });
});
