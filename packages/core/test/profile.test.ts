import { describe, expect, it } from 'vitest';
import {
  applyProfile,
  deepMerge,
  disallowedPaths,
  literalSecretPaths,
  parseProfile,
  stringifyProfile,
  validateProfile,
} from '../src/profile.js';

/*
 * Property 9（需求 22.4）：合法的配置档，序列化再反序列化得到等价对象。
 * 不引入 fast-check：用一组覆盖各种形状的样例 + 带种子的随机生成。
 */

function rng(seed: number) {
  let s = seed >>> 0;
  return () => {
    s = (s * 1664525 + 1013904223) >>> 0;
    return s / 0x1_0000_0000;
  };
}

function genValue(rand: () => number, depth: number): unknown {
  const r = rand();
  if (depth <= 0 || r < 0.35) {
    const k = Math.floor(rand() * 4);
    return k === 0 ? Math.floor(rand() * 1000) : k === 1 ? rand() < 0.5 : k === 2 ? `v${Math.floor(rand() * 99)}` : `env:KEY_${Math.floor(rand() * 9)}`;
  }
  if (r < 0.55) return Array.from({ length: Math.floor(rand() * 3) + 1 }, () => Math.floor(rand() * 50));
  const obj: Record<string, unknown> = {};
  const n = Math.floor(rand() * 3) + 1;
  for (let i = 0; i < n; i++) obj[`k${Math.floor(rand() * 6)}`] = genValue(rand, depth - 1);
  return obj;
}

describe('配置档', () => {
  it('对象深合并，数组和标量整体替换，null 删除', () => {
    const base = { a: { b: 1, c: [1, 2], d: { e: 1 } }, x: 1, drop: 1 };
    const merged = deepMerge(base, { a: { c: [9], d: { f: 2 } }, x: 2, drop: null });
    expect(merged).toEqual({ a: { b: 1, c: [9], d: { e: 1, f: 2 } }, x: 2 });
  });

  it('白名单之外的字段直接报错', () => {
    expect(disallowedPaths({ privacy: { localOnly: true } })).toEqual([]);
    expect(disallowedPaths({ secretRef: 'env:X' })).toEqual(['secretRef']);
    expect(disallowedPaths({ privacy: { systemMessages: 'inspect' } })).toEqual(['privacy.systemMessages']);
    expect(() => validateProfile('bad', { notify: { ntfy: {} } })).toThrow(/不允许覆盖/);
  });

  it('档位里不能有明文密钥', () => {
    expect(literalSecretPaths({ engines: { providers: { a: { env: { apiKey: 'sk-abc' } } } } })).toEqual([
      'engines.providers.a.env.apiKey',
    ]);
    expect(literalSecretPaths({ runtime: { homeTokenRef: 'env:HOME_TOKEN', token: 'env:T' } })).toEqual([]);
    expect(() => applyProfile({}, 'p', { runtime: { token: 'plain-secret' } })).toThrow(/明文密钥/);
  });

  it('应用档位后，未覆盖的基础配置保持不变', () => {
    const out = applyProfile(
      { server: { host: '127.0.0.1', port: 8700 }, secretRef: 'env:HEARTH_SECRET' },
      'phone',
      { server: { port: 9000 }, runtime: { kind: 'phone' } },
    );
    expect(out).toEqual({
      server: { host: '127.0.0.1', port: 9000 },
      secretRef: 'env:HEARTH_SECRET',
      runtime: { kind: 'phone' },
    });
  });

  it('往返：序列化再反序列化得到等价对象（随机样例）', () => {
    const roots = ['server', 'runtime', 'replication', 'mind', 'cost'] as const;
    for (let seed = 1; seed <= 60; seed++) {
      const rand = rng(seed);
      const profile: Record<string, unknown> = {};
      for (const root of roots) {
        if (rand() < 0.6) profile[root] = { k0: genValue(rand, 3), k1: genValue(rand, 2) };
      }
      const checked = validateProfile('gen', profile);
      const round = parseProfile(stringifyProfile(checked));
      expect(round).toEqual(checked);
    }
  });
});
