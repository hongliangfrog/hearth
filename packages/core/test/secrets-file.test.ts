/**
 * 密钥文件权限与版本号读取（docs/R05_PLAN.md W13.2 / W12.2）。
 * 都是纯函数：fs 只在 inspectSecretFile / hearthVersion 里碰，这里不断那一段。
 */
import { describe, expect, it } from 'vitest';
import { parseVersion, secretFileProblem } from '@hearth/core';

describe('secretFileProblem：只问「别人能不能读」', () => {
  it('600 与 400 都算安全', () => {
    expect(secretFileProblem(0o100600)).toBeNull();
    expect(secretFileProblem(0o100400)).toBeNull();
  });

  it('组或其他用户有任何读/写/执行位都是问题', () => {
    expect(secretFileProblem(0o100640)).toContain('0640'); // 组可读
    expect(secretFileProblem(0o100604)).toContain('0604'); // 其他用户可读
    expect(secretFileProblem(0o100666)).toContain('0666');
    expect(secretFileProblem(0o100620)).toContain('0620'); // 组可写也算
  });

  it('只看低 9 位：setuid 这类特殊位不在这一项的判定里', () => {
    expect(secretFileProblem(0o104600)).toBeNull();
  });
});

describe('parseVersion', () => {
  it('取到版本号，顺手去掉多余空白', () => {
    expect(parseVersion('{"name":"hearth","version":"0.1.0"}')).toBe('0.1.0');
    // 值里要写转义后的 \n：JSON 字符串里直接放真换行是非法 JSON，parse 会先失败
    expect(parseVersion('{"version":" 1.2.3 \\n"}')).toBe('1.2.3');
  });

  it('没有、空串、不是字符串、坏 JSON 都返回 undefined', () => {
    expect(parseVersion('{}')).toBeUndefined();
    expect(parseVersion('{"version":""}')).toBeUndefined();
    expect(parseVersion('{"version":7}')).toBeUndefined();
    expect(parseVersion('不是 JSON')).toBeUndefined();
  });
});
