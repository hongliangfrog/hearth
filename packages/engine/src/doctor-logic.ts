import { isAbsolute, join, resolve } from 'node:path';

/*
 * `hearthd doctor` 的外部引擎检查用的纯函数（docs/R05_PLAN.md W6.4）。
 *
 * 一律不启子进程、不开 shell：可执行文件用 PATH 逐目录拼路径 + existsSync 判断，
 * 插件文件用路径拼接 + existsSync 判断。这样 doctor 在没有装 dsh 的机器上也只是
 * 报一个 ✗，不会卡住或误装东西。
 */

export interface ExecutableCheck {
  /** 找到的可执行文件绝对路径；没找到为 null */
  found: string | null;
  /** 找过的目录（失败时告诉主人该往哪看） */
  searched: string[];
}

/**
 * 等价于 `which <command>`，但不经过 shell。
 * 带斜杠的 command（绝对路径或相对路径）直接按路径判断；否则遍历 PATH。
 */
export function whichExecutable(
  command: string,
  pathValue: string | undefined,
  exists: (p: string) => boolean,
): ExecutableCheck {
  if (command.includes('/')) {
    const p = isAbsolute(command) ? command : resolve(command);
    return { found: exists(p) ? p : null, searched: [p] };
  }
  const dirs = (pathValue ?? '')
    .split(':')
    .map((d) => d.trim())
    .filter((d) => d !== '');
  const searched = dirs.map((d) => join(d, command));
  const hit = searched.find((p) => exists(p)) ?? null;
  return { found: hit, searched: dirs };
}

export interface PatchCandidateInput {
  /** DSH_HOME（已解析成绝对路径）；未配置时只查 --patch 参数 */
  home?: string;
  profile: string;
  /** 引擎配置的命令行参数（`--patch <文件>` 出现在这里） */
  args: readonly string[];
  /** dsh 的工作目录：args 里的相对路径按它解析 */
  cwd: string;
}

/**
 * dsh 的插件/补丁文件可能出现在两处（deploy/dsh/README.md）：
 * 命令行 `--patch` 指定的文件，以及 `$DSH_HOME/profiles/<profile>/cordis.patch.yml`。
 */
export function patchFileCandidates(o: PatchCandidateInput): string[] {
  const out: string[] = [];
  for (let i = 0; i < o.args.length; i++) {
    if (o.args[i] !== '--patch') continue;
    const v = o.args[i + 1];
    if (!v) continue;
    out.push(isAbsolute(v) ? v : resolve(o.cwd, v));
  }
  if (o.home) out.push(join(o.home, 'profiles', o.profile, 'cordis.patch.yml'));
  return [...new Set(out)];
}

/** 补丁文件里 Hearth 的 MCP 配置应当有的标记。 */
const MCP_HINTS = ['dsh-mcp-client', 'hearth'] as const;

/**
 * 检查补丁内容有没有把家庭工具接进来：插件在、serverName 是 hearth、url 指向本机的 /mcp。
 * 读不到内容时返回 ok:null（需人工核对），不当成失败——插件可能写在 dsh 自己的 profile 里。
 */
export function checkMcpInPatch(
  text: string | null,
  hearthMcpUrl: string,
  fromFile: string | null,
): { ok: boolean | null; detail: string } {
  if (text === null) {
    return {
      ok: null,
      detail: fromFile
        ? `读不到补丁文件（${fromFile}），请人工核对 dsh 的 MCP 配置`
        : '没有发现 cordis.patch.yml 或 --patch 参数，家庭工具不会出现在 dsh 里',
    };
  }
  const flat = text.replace(/\s+/g, ' ').toLowerCase();
  const hasPlugin = flat.includes(MCP_HINTS[0]);
  const hasServer = flat.includes('hearth');
  const url = hearthMcpUrl.toLowerCase();
  // 地址有两种合法写法：① 字面量 `${hearthBaseUrl}/mcp`；② deploy 模板里的 `!!js` 表达式，
  // 用 HEARTH_BASE_URL 环境变量拼出、结尾同样是 /mcp。后者在原文里被插值切成两段，
  // 静态匹配不到连续字面量，所以只要认得「引用了 HEARTH_BASE_URL 且落到 /mcp」就算接上了——
  // 真·接错地址（既非本机字面量、又无 HEARTH_BASE_URL）仍会判失败。
  const hasUrl = flat.includes(url) || (flat.includes('hearth_base_url') && flat.includes('/mcp'));
  if (hasPlugin && hasServer && hasUrl) {
    return { ok: true, detail: `补丁已接入 Hearth MCP（${hearthMcpUrl}）` };
  }
  const missing = [
    !hasPlugin ? '缺少 dsh-mcp-client 插件' : null,
    !hasServer ? '没有 serverName: hearth' : null,
    !hasUrl ? `没有指向 ${hearthMcpUrl}` : null,
  ].filter((s): s is string => s !== null);
  return { ok: false, detail: `补丁 ${fromFile ?? ''} 未正确接入家庭工具：${missing.join('、')}` };
}

/** 期望的工具名与实际可见的工具名之差（保持期望表里的顺序，方便逐字比对）。 */
export function missingToolNames(expected: readonly string[], actual: readonly string[]): string[] {
  const seen = new Set(actual);
  return expected.filter((n) => !seen.has(n));
}

/**
 * DSH 自带的高危工具（D2 安全项）：终端、本机文件读写、联网、技能执行。
 * 家庭智能体只通过 Hearth 受控工具办事，这些补丁里必须 `disabled: true`。
 */
export const HIGH_RISK_BUILTIN_TOOLS = [
  'tool-bash',
  'tool-pwsh',
  'tool-fs',
  'tool-web',
  'tool-skill',
] as const;

/**
 * 从补丁原文里抽出“硬禁用”（`- id: X` 紧跟 `disabled: true`）的插件 id 集合。
 * `disabled: !!js …` 这种条件禁用不算硬禁用（本项安全要求是明确禁用）。
 */
export function patchDisabledTools(text: string): Set<string> {
  const off = new Set<string>();
  const lines = text.split('\n');
  let curId: string | null = null;
  let curDisabled = false;
  const flush = (): void => {
    if (curId && curDisabled) off.add(curId);
  };
  for (const raw of lines) {
    const idM = /^\s*-\s+id:\s*([A-Za-z0-9_-]+)\s*$/.exec(raw);
    if (idM) {
      flush();
      curId = idM[1] ?? null;
      curDisabled = false;
      continue;
    }
    if (curId && /^\s+disabled:\s*true\s*$/.test(raw)) curDisabled = true;
  }
  flush();
  return off;
}

/**
 * 检查补丁里高危自带工具是否均已禁用。读不到内容时 ok:null（人工核对），不当成失败。
 */
export function checkToolsDisabled(
  text: string | null,
  required: readonly string[] = HIGH_RISK_BUILTIN_TOOLS,
): { ok: boolean | null; detail: string } {
  if (text === null) return { ok: null, detail: '读不到补丁文件，无法核对自带工具是否禁用' };
  const off = patchDisabledTools(text);
  const notOff = required.filter((id) => !off.has(id));
  if (notOff.length === 0) return { ok: true, detail: `高危自带工具已禁用：${required.join('、')}` };
  return { ok: false, detail: `补丁未禁用高危自带工具：${notOff.join('、')}` };
}

/** dsh 引擎的健康摘要（诊断页与 doctor 共用的一句话）。 */
export function describeHandshake(detail: string | undefined): string {
  const d = (detail ?? '').trim();
  if (!d) return '未握手';
  return (d.split('\n')[0] ?? '').slice(0, 160);
}
