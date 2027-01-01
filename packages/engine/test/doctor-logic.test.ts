import { join, resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  checkMcpInPatch,
  checkToolsDisabled,
  describeHandshake,
  missingToolNames,
  patchDisabledTools,
  patchFileCandidates,
  whichExecutable,
} from '../src/doctor-logic.js';

const MCP_URL = 'http://127.0.0.1:8700/mcp';

describe('whichExecutable（不起 shell 的 which）', () => {
  it('带斜杠的命令按路径判断', () => {
    const exists = (p: string) => p === '/opt/dsh/bin.js';
    expect(whichExecutable('/opt/dsh/bin.js', '/usr/bin', exists)).toEqual({
      found: '/opt/dsh/bin.js',
      searched: ['/opt/dsh/bin.js'],
    });
    expect(whichExecutable('/opt/nope/bin.js', '/usr/bin', exists).found).toBe(null);
  });

  it('裸命令遍历 PATH，取第一个命中的目录', () => {
    const seen: string[] = [];
    const exists = (p: string) => {
      seen.push(p);
      return p === '/b/dsh';
    };
    const r = whichExecutable('dsh', '/a:/b:/c', exists);
    expect(r.found).toBe('/b/dsh');
    // 命中后就该停下来，不必再找第三个目录
    expect(seen).toEqual(['/a/dsh', '/b/dsh']);
    expect(r.searched).toEqual(['/a', '/b', '/c']);
  });

  it('PATH 为空或没有可执行文件：found 为 null 并把找过的目录报出来', () => {
    const none = whichExecutable('dsh', undefined, () => false);
    expect(none.found).toBe(null);
    expect(none.searched).toEqual([]);
    const miss = whichExecutable('dsh', '/a::/b', () => false);
    expect(miss.found).toBe(null);
    expect(miss.searched).toEqual(['/a', '/b']);
  });
});

describe('patchFileCandidates', () => {
  it('--patch 的相对路径按 dsh 的 cwd 解析，绝对路径原样保留', () => {
    const cands = patchFileCandidates({
      args: ['--profile', 'sdk', '--patch', '../deploy/dsh/hearth.patch.yml'],
      cwd: '/data/workspace/dsh-workspace',
      profile: 'sdk',
    });
    expect(cands).toEqual([
      resolve('/data/workspace/dsh-workspace', '../deploy/dsh/hearth.patch.yml'),
    ]);
  });

  it('命令行与 $DSH_HOME/profiles/<profile>/cordis.patch.yml 都算，重复的只留一份', () => {
    const cands = patchFileCandidates({
      home: '/data/dsh-home',
      profile: 'sdk',
      args: ['--patch', '/abs/one.yml', '--patch', '/abs/one.yml', '--patch'],
      cwd: '/cwd',
    });
    expect(cands).toEqual([
      '/abs/one.yml',
      join('/data/dsh-home', 'profiles', 'sdk', 'cordis.patch.yml'),
    ]);
  });

  it('没有 home 也没有 --patch 时返回空表（由调用方标 ?，不当成失败）', () => {
    expect(patchFileCandidates({ profile: 'sdk', args: [], cwd: '/cwd' })).toEqual([]);
  });
});

describe('checkMcpInPatch', () => {
  it('补丁里有插件、serverName 与地址：通过', () => {
    const text = `
- id: mcp-client
  plugin: dsh-mcp-client
  config:
    servers:
      - serverName: hearth
        transport: streamable-http
        url: ${MCP_URL}
`;
    expect(checkMcpInPatch(text, MCP_URL, '/p/cordis.patch.yml')).toMatchObject({
      ok: true,
      detail: `补丁已接入 Hearth MCP（${MCP_URL}）`,
    });
  });

  it('地址是 deploy 模板的 !!js 写法（HEARTH_BASE_URL 拼 /mcp）：也通过', () => {
    // deploy/dsh/hearth.patch.yml 的真实写法：url 被 `${…}/mcp` 插值切成两段，
    // 旧版静态匹配不到连续字面量会误报 ✗。修复后应认得这种模板。
    const text =
      '- id: mcp-hearth\n  name: "@deepseek-ai/dsh-mcp-client"\n  config:\n' +
      '    serverName: hearth\n    transport: streamable-http\n' +
      '    url: !!js "`${process.env.HEARTH_BASE_URL ?? \'http://127.0.0.1:8700\'}/mcp`"\n';
    expect(checkMcpInPatch(text, MCP_URL, '/p/cordis.patch.yml')).toMatchObject({ ok: true });
  });

  it('地址不对：指出少了哪一项', () => {
    const r = checkMcpInPatch(
      '- plugin: dsh-mcp-client\n  serverName: hearth\n  url: http://evil.example/mcp\n',
      MCP_URL,
      '/p/cordis.patch.yml',
    );
    expect(r.ok).toBe(false);
    expect(r.detail).toContain(`没有指向 ${MCP_URL}`);
    expect(r.detail).not.toContain('缺少 dsh-mcp-client');
  });

  it('三项全缺：逐条列出', () => {
    const r = checkMcpInPatch('- id: something-else\n', MCP_URL, '/p/a.yml');
    expect(r.ok).toBe(false);
    expect(r.detail).toContain('缺少 dsh-mcp-client 插件');
    expect(r.detail).toContain('没有 serverName: hearth');
    expect(r.detail).toContain(`没有指向 ${MCP_URL}`);
  });

  it('读不到内容返回 null（需人工核对），不是失败', () => {
    expect(checkMcpInPatch(null, MCP_URL, '/p/a.yml')).toMatchObject({
      ok: null,
      detail: '读不到补丁文件（/p/a.yml），请人工核对 dsh 的 MCP 配置',
    });
    expect(checkMcpInPatch(null, MCP_URL, null)).toMatchObject({
      ok: null,
      detail: '没有发现 cordis.patch.yml 或 --patch 参数，家庭工具不会出现在 dsh 里',
    });
  });
});

describe('missingToolNames 与握手摘要', () => {
  it('只报缺失项，并保持期望表的顺序', () => {
    const expected = ['memory_save', 'reminder_create', 'matter_create', 'web_fetch'];
    expect(missingToolNames(expected, ['matter_create', 'reminder_create', 'memory_save'])).toEqual(
      ['web_fetch'],
    );
    expect(missingToolNames(expected, expected)).toEqual([]);
    expect(missingToolNames([], ['x'])).toEqual([]);
  });

  it('握手摘要：取第一行、限长 160、没内容说“未握手”', () => {
    expect(describeHandshake(undefined)).toBe('未握手');
    expect(describeHandshake('   ')).toBe('未握手');
    expect(describeHandshake('deepseek-harness-sdk-runtime 0.0.1\n后面的 stderr')).toBe(
      'deepseek-harness-sdk-runtime 0.0.1',
    );
    expect(describeHandshake(`x${'y'.repeat(300)}`).length).toBe(160);
  });
});

describe('高危自带工具的禁用核对（D2）', () => {
  const patch = `- id: system-prompt
  config:
    personaPrefix: ''
- id: tool-bash
  disabled: true
- id: tool-pwsh
  disabled: true
- id: tool-fs
  disabled: true
- id: tool-web
  disabled: true
- id: tool-skill
  disabled: true
- id: workspace-dependencies
  disabled: !!js >-
    process.env.X === '1'
- insert:
    - id: mcp-hearth
      config:
        serverName: hearth
`;

  it('只抽“硬禁用”（disabled: true），条件禁用与未禁用都不算', () => {
    const off = patchDisabledTools(patch);
    expect([...off].sort()).toEqual(['tool-bash', 'tool-fs', 'tool-pwsh', 'tool-skill', 'tool-web']);
    // workspace-dependencies 是 !!js 条件禁用，不算硬禁用
    expect(off.has('workspace-dependencies')).toBe(false);
  });

  it('五个高危工具全禁 → ok:true', () => {
    expect(checkToolsDisabled(patch)).toMatchObject({ ok: true });
  });

  it('漏了 tool-web / tool-fs → ok:false 且列出来', () => {
    const partial = [
      '- id: tool-bash',
      '  disabled: true',
      '- id: tool-pwsh',
      '  disabled: true',
      '- id: tool-skill',
      '  disabled: true',
    ].join('\n');
    const r = checkToolsDisabled(partial);
    expect(r.ok).toBe(false);
    expect(r.detail).toContain('tool-fs');
    expect(r.detail).toContain('tool-web');
  });

  it('读不到补丁 → ok:null（人工核对，不算失败）', () => {
    expect(checkToolsDisabled(null).ok).toBe(null);
  });
});
