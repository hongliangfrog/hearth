import { describe, expect, it } from 'vitest';
import { hearthVersion, parseVersion, parseVersionText } from '../src/version.js';

/*
 * 版本号读取（docs/R05_PLAN.md W12.2）。
 * 这一层最容易出错的地方不是解析，是「读不到时怎么办」：
 * 健康检查不能因为版本读不出来就 500，所以规则是——宁可报 unknown，绝不抛。
 */

describe('parseVersion：package.json 形态', () => {
  it('取 version 字段并去空格', () => {
    expect(parseVersion('{"name":"hearth","version":" 0.1.0 "}')).toBe('0.1.0');
  });

  it('缺字段、类型不对、不是 JSON，一律 undefined（交给调用方兜 unknown）', () => {
    expect(parseVersion('{"name":"hearth"}')).toBeUndefined();
    expect(parseVersion('{"version":1}')).toBeUndefined();
    expect(parseVersion('{"version":""}')).toBeUndefined();
    expect(parseVersion('{"version":"   "}')).toBeUndefined();
    expect(parseVersion('不是 JSON')).toBeUndefined();
    expect(parseVersion('')).toBeUndefined();
  });
});

describe('parseVersionText：包里 VERSION 文件形态', () => {
  it('取首行', () => {
    expect(parseVersionText('0.1.0\n')).toBe('0.1.0');
    expect(parseVersionText('  0.1.0  ')).toBe('0.1.0');
  });

  it('手改加了注释或空行，仍拿首行；首行是空的才算读不到', () => {
    expect(parseVersionText('0.1.0\n# 由 pack.sh 写入\n')).toBe('0.1.0');
    expect(parseVersionText('\n0.1.0\n')).toBeUndefined();
    expect(parseVersionText('')).toBeUndefined();
  });
});

describe('hearthVersion：三种运行位置都不该抛', () => {
  it('在仓库里跑（源码或 dist）能拿到一个 x.y.z', () => {
    // 上层某处一定有 package.json：packages/core/package.json 或 apps/hearthd/package.json
    expect(hearthVersion()).toMatch(/^\d+\.\d+\.\d+/);
  });

  it('两次调用结果一致（内部缓存，健康检查不该每次读盘）', () => {
    expect(hearthVersion()).toBe(hearthVersion());
  });
});
