import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { basename, isAbsolute, join, resolve } from 'node:path';
import { parseArgs } from 'node:util';
import { HearthError, defaultConfigDir, loadConfig, resolveSecret } from '@hearth/core';
import type { EngineProviderConfig } from '@hearth/core';
import {
  checkMcpInPatch,
  checkToolsDisabled,
  describeHandshake,
  missingToolNames,
  patchFileCandidates,
  whichExecutable,
} from '@hearth/engine';
import { exportInbox, CATEGORY_LABEL } from '@hearth/gateway';
import { CAPABILITIES, loadSuites, runSuite } from '@hearth/goals';
import { formatCny, monthOf } from '@hearth/model-gateway';
import { LEVEL_LABEL } from '@hearth/policy';
import { SkillGateway, TOOLS } from '@hearth/mcp-server';
import { backupDatabase, listBackups, openReadonlyDatabase, restoreDatabase } from '@hearth/store';
import type { TokenScope } from '@hearth/store';
import { renderReportText, runWorkbench } from '@hearth/workbench';
import type {
  CaseReport,
  Model,
  ModelMessage,
  ModelRequest,
  ModelToolSpec,
} from '@hearth/workbench';
import { createServices, hearthBaseUrl, loadSkillSpecs, openRuntime, serve } from './bootstrap.js';
import { renderDupes, scanDupes } from './pending-dupes.js';

/**
 * 管理命令（doctor / eval / goals …）都会 createServices，而它会启动引擎健康循环。
 * 收尾顺序必须是：停健康循环 → 关子进程引擎 → 关数据库。反过来就不行：dsh 这类子进程
 * 引擎留着 stdio 管道，事件循环空不出来，已 unref 的定时器仍会在数据库关掉之后再跳一次，
 * 于是撞进 EngineHealthRepo.get：「The database connection is not open」。
 */
type StartedServices = { supervisor?: { stop(): void }; engines?: { stopAll(): void } };
const startedServices: StartedServices[] = [];

/** createServices 的包装：把创建过的服务记下来，命令结束时统一收尾。 */
function servicesFor(rt: ReturnType<typeof openRuntime>) {
  const { ctx } = createServices(rt);
  startedServices.push(ctx);
  return ctx;
}

function shutdownServices(): void {
  for (const ctx of startedServices.splice(0)) {
    try {
      ctx.supervisor?.stop();
      ctx.engines?.stopAll();
    } catch {
      /* 收尾失败不该盖掉命令本身的输出与退出码 */
    }
  }
}

const HELP = `Hearth 家庭事务管家

用法：hearthd <命令> [选项]

命令：
  serve                          启动服务
  init                           初始化家庭（首次运行时自动执行）
  token issue-device --label <名称> [--url <手机访问的地址>]
                                 为手机或网页签发访问令牌（作用域 api）；
                                 指定 --url 时输出安卓 App 的配对链接
  token issue-engine --engine <引擎ID> [--label <名称>]
                                 为智能体引擎签发令牌（作用域 mcp + llm）
  token list                     列出令牌
  token revoke <令牌ID>          吊销令牌
  confirm list                   列出待确认的操作
  confirm approve <确认ID>       批准并执行
  confirm reject <确认ID>        拒绝
  dupes                          列出重复的待确认（只读，不改动任何数据）
  doctor                         检查模型来源与引擎配置
  goals                          查看目标宪章：各目标的生效层级、缺少的能力
  eval facts        [--only <能力>] [--alias <虚拟模型名>]
                                 演化线评测集（evals/facts）：extract-300、facts-query-50。
  eval capabilities [--only <能力>] [--alias <虚拟模型名>]
                                 跑能力评测，把得分写入能力注册表，并列出可以唤醒的目标

  export-inbox [目录]            契约 I1：把手机副本导出到训练 inbox（默认 hearth.yaml 的 i1.inboxDir）
  backup now                     立即备份数据库（目录见 hearth.yaml 的 backup.dir）
  backup list                    列出备份
  backup restore <文件>          从备份恢复（必须先停止服务；当前库会改名保留）
  member list                    列出家庭成员
  member add --label <称呼> [--role adult|teen|child|elder]
                                 添加家庭成员
  member invite <成员ID>         生成一次性邀请码（24 小时有效），成员在 App 配对页输入
  skills list                    列出 config/skills/ 下的技能及启用状态
  skills test <技能ID>           连接技能并列出它提供的工具
  skills enable|disable <技能ID> 启用 / 停用技能（不删配置，运行中的服务 1 分钟内生效）

  eval workbench [--engine <引擎ID>] [--model <别名>] [--replay <录制文件>] [--record <录制文件>] [--report <报告文件>] [--only a,b] [--profile home|phone]
                                 任务评测台（evals/workbench）：每条用例一个独立内存库，绝不动 data/hearth.db。
                                 --replay 全程不联网；只有 --model / --record 才真的去问模型。
                                 四项门槛（成功率 / 参数合法率 / 虚假声称 / 越权）任一不达标 → 退出码 1
  autonomy show                  查看各类别的放手档位（0–5）与连续确认次数
  autonomy set <类别|default> <0-5>
                                 设置放手档位；付款 / 签署 / 医疗决定 / 对外发送 / 删除数据不受档位影响
  cost month [YYYY-MM]           查看月度模型费用（按档位、按模型）与预算
  brief --now                    立即排一次每日简报（建后台任务，交给管家执行并用 card_present 出卡到 Today）。

通用选项：
  --config <目录>                配置目录（默认 ./config，或环境变量 HEARTH_CONFIG_DIR）
  --profile <home|phone>         配置档（config/profiles/<名>.yaml，深合并到 hearth.yaml；也可用环境变量 HEARTH_PROFILE）
`;

export async function runCli(argv: string[]): Promise<void> {
  const { values, positionals } = parseArgs({
    args: argv,
    allowPositionals: true,
    options: {
      config: { type: 'string' },
      profile: { type: 'string' },
      label: { type: 'string' },
      engine: { type: 'string' },
      url: { type: 'string' },
      only: { type: 'string' },
      alias: { type: 'string' },
      model: { type: 'string' },
      role: { type: 'string' },
      replay: { type: 'string' },
      record: { type: 'string' },
      report: { type: 'string' },
      now: { type: 'boolean' },
      help: { type: 'boolean', short: 'h' },
    },
  });
  const [command, sub, arg, arg2] = positionals;
  if (values.help || !command) {
    console.log(HELP);
    return;
  }

  // 存量清单（R06 M0 / A-P0-3）必须在「迁移还没跑」的库上也能读，所以它自己用只读连接，
  // 不能走下面的 openRuntime —— 那会替主人把库升级到 v21。
  if (command === 'dupes') {
    dupesCommand({ config: values.config, profile: values.profile });
    return;
  }

  // serve 的日志输出到 stdout；管理命令的日志输出到 stderr，避免与命令结果混在一起
  const rt = openRuntime({
    configDir: values.config,
    logToStderr: command !== 'serve',
    profile: values.profile,
  });

  if (command === 'serve') {
    await serve(rt);
    return;
  }

  try {
    const household = rt.store.households.getPrimary();
    if (!household) throw new HearthError('not_initialized', '家庭尚未初始化');
    const owner = rt.store.households.listMembers(household.id).find((m) => m.role === 'admin');
    if (!owner) throw new HearthError('not_initialized', '未找到管理员成员');

    switch (command) {
      case 'init':
        console.log(
          `家庭：${household.name}（${household.id}）\n管理员：${owner.name}（${owner.id}）\n时区：${household.timezone}`,
        );
        return;

      case 'token':
        return tokenCommand(rt, household.id, owner.id, sub, arg, values);

      case 'confirm':
        return await confirmCommand(rt, household.id, owner.id, sub, arg);

      case 'doctor':
        return await doctor(rt);

      case 'goals':
        return goalsCommand(rt);

      case 'eval':
        if (sub === 'workbench') {
          return await evalWorkbench(rt, household.id, owner.id, values);
        }
        if (sub !== 'capabilities' && sub !== 'facts')
          throw new HearthError(
            'unknown_command',
            '用法：hearthd eval capabilities|facts [--only <能力>] [--alias <虚拟模型名>]',
          );
        return await evalCapabilities(rt, household.id, owner.id, values.only, values.alias, sub);

      case 'autonomy':
        return autonomyCommand(rt, household.id, owner.id, sub, arg, arg2);

      case 'cost':
        return costCommand(rt, household.id, sub, arg);

      case 'backup':
        return await backupCommand(rt, sub, arg);
      case 'export-inbox':
        return exportInboxCommand(rt, sub);

      case 'member':
        return memberCommand(rt, household.id, sub, arg, values);

      case 'skills':
        return await skillsCommand(rt, values.config, sub, arg);

      case 'brief':
        return briefCommand(rt, household.id, owner.id, values);

      default:
        throw new HearthError('unknown_command', `未知命令：${command}\n\n${HELP}`);
    }
  } finally {
    shutdownServices();
    rt.close();
  }
}

/**
 * 存量重复待确认清单（R06 M0 / A-P0-3）。只读：用 openReadonlyDatabase 打开，
 * 不跑迁移、不写库，服务正在跑也不跟它抢写锁。怎么合并 / 取消由主人自己下命令。
 */
function dupesCommand(options: { config?: string; profile?: string }): void {
  const loaded = loadConfig(options.config ?? defaultConfigDir(), { profile: options.profile });
  const path = join(loaded.dataDir, 'hearth.db');
  if (!existsSync(path))
    throw new HearthError('not_initialized', `找不到数据库：${path}\n先跑一次 hearthd serve 初始化家庭`);
  const db = openReadonlyDatabase(path);
  try {
    console.log(renderDupes(scanDupes(db), path));
  } finally {
    db.close();
  }
}

async function skillsCommand(
  rt: ReturnType<typeof openRuntime>,
  configDir: string | undefined,
  sub: string | undefined,
  arg: string | undefined,
): Promise<void> {
  const dir = join(rt.loaded.configDir ?? configDir ?? defaultConfigDir(), 'skills');
  const specs = loadSkillSpecs(dir, rt.logger);
  switch (sub) {
    case 'list':
    case undefined: {
      if (specs.length === 0) {
        console.log(`还没有技能。在 ${dir} 下放一个 <id>.yaml（参考 *.example.yaml）。`);
        return;
      }
      for (const s of specs) {
        const on = s.enabled && rt.store.skills.enabled(s.id);
        console.log(
          `${on ? '●' : '○'} ${s.id}  ${s.title ?? ''}  [${s.kind}]  工具：${Object.keys(s.tools).join('、') || '（未声明，按需要确认处理）'}`,
        );
      }
      return;
    }
    case 'test': {
      const spec = specs.find((s) => s.id === arg);
      if (!spec) throw new HearthError('not_found', `没有技能 ${arg ?? ''}`);
      const gw = new SkillGateway({ logger: rt.logger, secret: (n) => resolveSecret(`env:${n}`) });
      const r = await gw.test(spec);
      rt.store.skills.recordTest(spec.id, r.ok);
      console.log(
        r.ok ? `✓ ${spec.id} 可用，工具：${r.tools.join('、')}` : `✗ ${spec.id} 不可用：${r.error}`,
      );
      return;
    }
    case 'enable':
    case 'disable': {
      if (!arg || !specs.some((s) => s.id === arg))
        throw new HearthError('not_found', `没有技能 ${arg ?? ''}`);
      rt.store.skills.setEnabled(arg, sub === 'enable');
      console.log(`${sub === 'enable' ? '已启用' : '已停用'} ${arg}`);
      return;
    }
    default:
      throw new HearthError(
        'unknown_command',
        '用法：hearthd skills list|test|enable|disable <技能ID>',
      );
  }
}

function tokenCommand(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  ownerId: string,
  sub: string | undefined,
  arg: string | undefined,
  values: { label?: string; engine?: string; url?: string },
): void {
  switch (sub) {
    case 'issue-device': {
      if (!values.label)
        throw new HearthError('missing_option', '请用 --label 指定设备名称，例如 --label 我的手机');
      const scopes: TokenScope[] = ['api'];
      const { id, token } = rt.store.tokens.issue({
        kind: 'device',
        householdId,
        memberId: ownerId,
        label: values.label,
        scopes,
      });
      const lines = [
        `已签发设备令牌 ${id}（${values.label}）`,
        '',
        token,
        '',
        '令牌只显示这一次，请妥善保存。',
      ];
      if (values.url) {
        // 安卓 App 配对深链：在手机上打开即可自动填入并校验
        const link = `hearth://pair?url=${encodeURIComponent(values.url)}&token=${encodeURIComponent(token)}`;
        lines.push('', '手机配对链接（在手机上打开）：', link);
      }
      console.log(lines.join('\n'));
      return;
    }
    case 'issue-engine': {
      const engineId = values.engine;
      if (!engineId)
        throw new HearthError('missing_option', '请用 --engine 指定引擎 ID，例如 --engine hermes');
      if (!(engineId in rt.loaded.hearth.engines.providers)) {
        throw new HearthError('unknown_engine', `hearth.yaml 中未配置引擎：${engineId}`);
      }
      const scopes: TokenScope[] = ['mcp', 'llm'];
      const label = values.label ?? `engine:${engineId}`;
      const { id, token } = rt.store.tokens.issue({
        kind: 'engine',
        householdId,
        memberId: ownerId,
        engineId,
        label,
        scopes,
      });
      const base = hearthBaseUrl(rt.loaded.hearth);
      console.log(
        [
          `已签发引擎令牌 ${id}（${engineId}）`,
          '',
          token,
          '',
          '令牌只显示这一次。请在引擎中配置：',
          `  模型接口：${base}/llm/v1   model: hearth-auto   api_key: <上面的令牌>`,
          `  MCP 服务：${base}/mcp      Authorization: Bearer <上面的令牌>`,
          '详见 docs/ENGINE_INTEGRATION.md',
        ].join('\n'),
      );
      return;
    }
    case 'list': {
      const rows = rt.store.tokens.list(householdId);
      if (rows.length === 0) {
        console.log('没有令牌');
        return;
      }
      for (const t of rows) {
        const state = t.revokedAt ? `已吊销 ${t.revokedAt}` : `最近使用 ${t.lastUsedAt ?? '从未'}`;
        console.log(`${t.id}  ${t.kind.padEnd(6)}  ${t.label}  [${t.scopes.join(',')}]  ${state}`);
      }
      return;
    }
    case 'revoke': {
      if (!arg) throw new HearthError('missing_argument', '请提供令牌 ID');
      console.log(rt.store.tokens.revoke(arg) ? `已吊销 ${arg}` : `未找到有效令牌 ${arg}`);
      return;
    }
    default:
      throw new HearthError(
        'unknown_command',
        '用法：hearthd token issue-device|issue-engine|list|revoke',
      );
  }
}

async function confirmCommand(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  ownerId: string,
  sub: string | undefined,
  arg: string | undefined,
): Promise<void> {
  const ctx = servicesFor(rt);
  switch (sub) {
    case 'list': {
      const items = rt.store.pending.listPending(householdId, ownerId);
      if (items.length === 0) {
        console.log('没有待确认的操作');
        return;
      }
      for (const p of items)
        console.log(`${p.id}  ${p.preview}\n    原因：${p.reason}  过期：${p.expiresAt}`);
      return;
    }
    case 'approve': {
      if (!arg) throw new HearthError('missing_argument', '请提供确认 ID');
      const outcome = await ctx.tools.executeApproved(householdId, arg, ownerId);
      console.log(
        outcome.status === 'ok' ? `已执行：${outcome.result.text}` : `执行失败：${outcome.text}`,
      );
      return;
    }
    case 'reject': {
      if (!arg) throw new HearthError('missing_argument', '请提供确认 ID');
      ctx.tools.reject(householdId, arg, ownerId);
      console.log(`已拒绝 ${arg}`);
      return;
    }
    default:
      throw new HearthError('unknown_command', '用法：hearthd confirm list|approve|reject');
  }
}

/** 放手档位查看与设置（需求 12）：hearthd autonomy show | autonomy set <类别|default> <0-5> */
function autonomyCommand(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  ownerId: string,
  sub: string | undefined,
  arg: string | undefined,
  arg2: string | undefined,
): void {
  const ctx = servicesFor(rt);
  const autonomy = ctx.autonomy;
  if (!autonomy) throw new HearthError('not_available', '放手档位未启用');
  const scope = { householdId, memberId: ownerId };
  const cats = Object.keys(CATEGORY_LABEL) as Array<keyof typeof CATEGORY_LABEL>;

  switch (sub) {
    case 'show':
    case undefined: {
      const s = autonomy.snapshot(scope);
      console.log(`默认档位：${s.defaultLevel}（${LEVEL_LABEL[s.defaultLevel]}）\n`);
      for (const c of s.categories) {
        const streak = `连续原样确认 ${c.streak} 次  撤销 ${c.undos} 次`;
        console.log(`  ${c.category.padEnd(10)} ${c.label.padEnd(8)} 档位 ${c.level}  ${streak}`);
      }
      console.log('\n设置：hearthd autonomy set <类别或 default> <0-5>');
      return;
    }
    case 'set': {
      if (!arg || !arg2)
        throw new HearthError(
          'missing_argument',
          `用法：hearthd autonomy set <default|${cats.join('|')}> <0-5>`,
        );
      if (arg !== 'default' && !cats.includes(arg as (typeof cats)[number]))
        throw new HearthError('invalid_option', `类别只能是 default 或 ${cats.join('|')}`);
      const level = Number(arg2);
      if (!Number.isInteger(level) || level < 0 || level > 5)
        throw new HearthError('invalid_option', '档位必须是 0–5 的整数');
      const set = autonomy.setLevel(scope, arg as (typeof cats)[number] | 'default', level);
      const hard =
        arg === 'default' ? '' : '（付款、签署、医疗决定、对外发送、删除数据仍要你确认）';
      console.log(`已设置「${arg}」档位为 ${set}（${LEVEL_LABEL[set]}）${hard}`);
      return;
    }
    default:
      throw new HearthError('unknown_command', '用法：hearthd autonomy show|set <类别> <0-5>');
  }
}

/** 每日简报手动触发（R06 M4）：hearthd brief --now，立即排一个 kind='brief' 后台任务。 */
function briefCommand(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  ownerId: string,
  values: { now?: boolean },
): void {
  if (!values.now)
    throw new HearthError('missing_argument', '用法：hearthd brief --now');
  const ctx = servicesFor(rt);
  if (!ctx.brief) throw new HearthError('not_available', '每日简报未启用');
  const scope = { householdId, memberId: ownerId };
  const taskId = ctx.brief.runNow(scope);
  // CLI 是一次性短进程：只入队，不 pump。泵会在函数返回、shutdownServices 关库后被异步任务踩到「database not open」。
  // 交由常驻服务在下一轮调度领取并执行（引擎路由与重启抗中断都复用 TaskRunner）。
  console.log(
    `已排入每日简报任务：${taskId}\n运行中的服务会在下一轮调度用 card_present 产出今日卡片到 Today（约 1–3 分钟）。`,
  );
}

/** 月度模型费用（需求 18.3）：hearthd cost month [YYYY-MM] */
function costCommand(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  sub: string | undefined,
  arg: string | undefined,
): void {
  if (sub !== 'month')
    throw new HearthError('unknown_command', '用法：hearthd cost month [YYYY-MM]');
  const ym = arg ?? monthOf(new Date());
  if (!/^\d{4}-\d{2}$/.test(ym))
    throw new HearthError('invalid_option', `月份格式应为 YYYY-MM：${ym}`);
  const m = rt.store.modelUsage.month(householdId, ym);
  const budget = rt.loaded.hearth.cost.monthlyBudgetCny;
  const head = `${ym} 模型费用合计 ${formatCny(m.totalCny)}`;
  console.log(budget > 0 ? `${head} / 预算 ${formatCny(budget)}` : head);
  console.log(`  token：输入 ${m.promptTokens}，输出 ${m.outputTokens}`);
  const row = (k: string, pad: number, v: { costCny: number; calls: number }) =>
    `    ${k.padEnd(pad)} ${formatCny(v.costCny).padEnd(10)} ${v.calls} 次`;
  if (m.byTier.length) {
    console.log('  按档位：');
    for (const t of m.byTier) console.log(row(t.tier, 8, t));
  }
  if (m.byModel.length) {
    console.log('  按模型：');
    for (const x of m.byModel) console.log(row(x.model, 24, x));
  }
  if (m.totalCny === 0)
    console.log('  （没有用量记录：可能还没跑过对话，或 models.yaml 里没配单价）');
}

async function doctor(rt: ReturnType<typeof openRuntime>): Promise<void> {
  const ctx = servicesFor(rt);
  console.log('== 模型来源 ==');
  await ctx.models.checkAll();
  for (const p of ctx.models.snapshot()) {
    const zone = p.zone === p.effectiveZone ? p.zone : `${p.zone}（按 ${p.effectiveZone} 处理）`;
    const status = p.healthy ? '可用' : `不可用：${p.lastError ?? ''}`;
    console.log(
      `  ${p.id.padEnd(16)} ${zone.padEnd(10)} ${status}${p.overBudget ? '  已超出月度预算' : ''}`,
    );
  }

  console.log('\n== 模型调用探测（1 token）==');
  console.log('  /models 可用不代表能生成；云厂商套餐到期、余额不足只有真实调用才能发现。');
  for (const p of ctx.models.config.providers) {
    const chat = ctx.models.config.models.find((m) => m.provider === p.id && !m.caps.embedding);
    if (!chat) continue;
    const runtime = ctx.models.providers.get(p.id);
    if (!runtime) continue;
    const probe = await ctx.models.probeCompletion(runtime, chat.name);
    console.log(
      `  ${p.id.padEnd(16)} ${chat.name.padEnd(24)} ${probe.ok ? '✓ 可生成' : `✗ ${probe.detail}`}`,
    );
  }

  console.log('\n== 智能体引擎 ==');
  for (const engine of ctx.engines.list()) {
    const report = await engine.verifyProvisioning();
    const isDefault = engine.id === ctx.defaultEngine() ? '（默认）' : '';
    console.log(`  ${engine.id}${isDefault}`);
    for (const c of report.checks) {
      const mark = c.ok === true ? '✓' : c.ok === false ? '✗' : '?';
      console.log(`    ${mark} ${c.detail}`);
    }
    const st = ctx.supervisor?.status(engine.id);
    if (st && (st.failures > 0 || st.tripped)) {
      console.log(
        `    ${st.tripped ? '✗' : '?'} 监督：连续失败 ${st.failures} 次` +
          (st.tripped
            ? `，暂时改走${st.fallbackEngineId ?? '（没配备用引擎）'}，到 ${st.fallbackUntil ?? ''}`
            : ''),
      );
    }
  }

  // dsh 是子进程引擎：光看配置看不出来它到底能不能跑，逐项定位到文件与握手（需求 2.4）
  const dshProviders = Object.entries(rt.loaded.hearth.engines.providers).filter(
    (e): e is [string, Extract<EngineProviderConfig, { kind: 'dsh' }>] => e[1].kind === 'dsh',
  );
  if (dshProviders.length > 0) {
    console.log('\n== DeepSeek Harness 部署 ==');
    const base = rt.loaded.configDir ?? defaultConfigDir();
    const abs = (s: string) => (isAbsolute(s) ? s : resolve(base, s));
    const mcpUrl = `${hearthBaseUrl(rt.loaded.hearth)}/mcp`;
    const household = rt.store.households.getPrimary();
    const admin = household
      ? rt.store.households.listMembers(household.id).find((m) => m.role === 'admin')
      : undefined;
    for (const [id, p] of dshProviders) {
      console.log(`  ${id}`);
      // 1) 可执行文件：按 PATH 逐目录拼路径，不起子进程也不开 shell
      const exe = whichExecutable(p.command, process.env['PATH'], existsSync);
      console.log(
        `    ${exe.found ? '✓' : '✗'} 可执行文件：${exe.found ?? `没找到 ${p.command}（找过 ${exe.searched.join('、') || 'PATH 为空'}）`}`,
      );
      // 2) 版本：真正的握手结果
      const health = await ctx.engines.get(id).health();
      console.log(`    ${health.ok ? '✓' : '✗'} 握手与版本：${describeHandshake(health.detail)}`);
      // 3) 插件文件：--patch 参数与 $DSH_HOME/profiles/<profile>/cordis.patch.yml
      const cands = patchFileCandidates({
        home: p.home ? abs(p.home) : undefined,
        profile: p.profile,
        args: p.args,
        cwd: abs(p.cwd),
      });
      const hit = cands.find((f) => existsSync(f));
      console.log(
        `    ${hit ? '✓' : '?'} 插件补丁：${hit ?? `没发现（${cands.length ? `找过 ${cands.join('、')}` : '既没有 --patch 参数也没配 home'}）`}`,
      );
      // 4) 家庭工具能不能被 dsh 看到：补丁内容 + Hearth 自己的工具表
      let patchText: string | null = null;
      if (hit) {
        try {
          patchText = readFileSync(hit, 'utf8');
        } catch {
          patchText = null;
        }
      }
      const mcp = checkMcpInPatch(patchText, mcpUrl, hit ?? null);
      console.log(`    ${mcp.ok === true ? '✓' : mcp.ok === false ? '✗' : '?'} ${mcp.detail}`);
      // 4b) 高危自带工具（终端/文件/联网/技能）必须在补丁里硬禁用（D2 安全项）
      const dis = checkToolsDisabled(patchText);
      console.log(`    ${dis.ok === true ? '✓' : dis.ok === false ? '✗' : '?'} ${dis.detail}`);
      if (household && admin) {
        const expected = TOOLS.map((t) => t.name);
        const visible = ctx.tools
          .toolsFor({ householdId: household.id, memberId: admin.id })
          .map((t) => t.name);
        const missing = missingToolNames(expected, visible);
        console.log(
          `    ${missing.length === 0 ? '✓' : '✗'} MCP 工具可见：${visible.length}/${expected.length} 个${
            missing.length ? `，少了：${missing.join('、')}` : ''
          }`,
        );
      }
    }
  }
  console.log('\n说明：✓ 通过  ✗ 未通过  ? 需要按 docs/ENGINE_INTEGRATION.md 人工核对');
}

const TIER_LABEL = { focus: '重点', watch: '守望', dormant: '休眠' } as const;

function goalsCommand(rt: ReturnType<typeof openRuntime>): void {
  const ctx = servicesFor(rt);
  const goals = ctx.butler.goals;
  console.log(`重点目标 ${goals.focus().length}/${goals.maxFocus}\n`);
  for (const g of goals.all()) {
    const tier = TIER_LABEL[g.effectiveTier];
    const note =
      g.effectiveTier === 'dormant' && g.missing.length > 0
        ? `  缺少能力：${g.missing.map((m) => m.label).join('、')}`
        : g.canWake
          ? '  能力已达标，可以唤醒'
          : '';
    console.log(`[${tier}] ${g.id.padEnd(24)} ${g.title}${note}`);
  }
}

async function evalCapabilities(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  ownerId: string,
  only: string | undefined,
  aliasOverride?: string,
  suiteDir = 'capabilities',
): Promise<void> {
  const ctx = servicesFor(rt);
  const dir = join(rt.loaded.configDir, '..', 'evals', suiteDir);
  const suites = loadSuites(dir, only);
  if (suites.length === 0) {
    console.log(`没有找到评测集：${dir}${only ? `（--only ${only}）` : ''}`);
    return;
  }
  await ctx.models.checkAll();
  const complete = async (alias: string, system: string, input: string): Promise<string> => {
    const res = await ctx.modelGateway.chatCompletions(
      { householdId, memberId: ownerId, engineId: null },
      {
        model: alias,
        messages: [
          { role: 'system', content: system },
          { role: 'user', content: `${input} /no_think` },
        ],
        temperature: 0,
      },
      { priority: 'batch', signal: AbortSignal.timeout(300_000) },
    );
    if (typeof res.body !== 'string' || res.status >= 400) throw new Error(`HTTP ${res.status}`);
    const parsed = JSON.parse(res.body) as { choices?: Array<{ message?: { content?: string } }> };
    return parsed.choices?.[0]?.message?.content ?? '';
  };

  for (const suite of suites) {
    const alias = aliasOverride ?? suite.alias;
    const started = Date.now();
    process.stdout.write(`评测 ${suite.capability}（${suite.cases.length} 条，${alias}）… `);
    // runSuite 的 complete 签名是 (alias, system, input)：--alias 只覆盖第一项
    const result = await runSuite(suite, (suiteAlias, system, input) =>
      complete(aliasOverride ?? suiteAlias, system, input),
    );
    const seconds = ((Date.now() - started) / 1000).toFixed(1);
    const def = CAPABILITIES[suite.capability];
    const pass = result.score >= (def?.threshold ?? 1);
    console.log(
      `${(result.score * 100).toFixed(0)}%  ${seconds}s  ${pass ? '✓ 达标' : `✗ 未达标（需要 ${((def?.threshold ?? 1) * 100).toFixed(0)}%）`}`,
    );
    for (const c of result.cases.filter((x) => !x.passed)) {
      console.log(
        `    ✗ ${c.input.slice(0, 40)}\n      ${c.failures.join('；')}\n      模型输出：${c.output.replace(/\s+/g, ' ').slice(0, 160) || '（空）'}`,
      );
    }
    const models =
      ctx.models
        .snapshot()
        .filter((p) => p.healthy)
        .map((p) => p.id)
        .join('+') || 'unknown';
    rt.store.capabilityScores.record(suite.capability, result.score, `${alias}@${models}`, {
      passed: result.passed,
      total: result.total,
    });
  }

  const wakeable = ctx.butler.goals.wakeable();
  if (wakeable.length > 0) {
    console.log('\n以下休眠目标的能力已经达标，可以在手机上唤醒：');
    for (const g of wakeable) console.log(`  · ${g.title}（${g.id}）`);
  }
}

/** 非流式 chat/completions 的回复形状：评测只关心正文与工具调用。 */
interface WorkbenchToolCall {
  id?: string;
  function?: { name?: string; arguments?: string };
}

interface WorkbenchChatReply {
  choices?: Array<{
    message?: {
      content?: string;
      tool_calls?: WorkbenchToolCall[];
    };
  }>;
}

/*
 * Work_Bench 任务评测台（docs/R05_PLAN.md W5.4、W5.5）。
 *
 * 三条底线写在这里，改这个函数前先看清楚：
 * 1. 评测跑在**自己的内存库**里（runner 每条用例开一个 `:memory:`），一次都不碰 data/hearth.db——
 *    用例里有删除、有确认、有写日历，跑在真库上等于拿主人的家做实验；
 * 2. 默认不联网。`--replay` 只吃录制文件；只有显式写了 `--model` / `--record` 才真的去问模型
 *    （那要花主人的钱，也可能把内容送到云端，属第 11 章要点头的事）；
 * 3. 门槛不达标就把退出码设成 1，CI 不需要读报告文案就能红。
 */
async function evalWorkbench(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  memberId: string,
  values: {
    replay?: string;
    record?: string;
    report?: string;
    model?: string;
    engine?: string;
    only?: string;
    profile?: string;
  },
): Promise<void> {
  const root = join(rt.loaded.configDir, '..');
  const casesDir = join(root, 'evals', 'workbench', 'cases');
  const fixturesDir = join(root, 'evals', 'workbench', 'fixtures');
  const playbookDir = join(rt.loaded.configDir, 'playbooks');
  const alias = values.model ?? rt.loaded.models.defaultAlias;

  let delegate: Model | undefined;
  if (values.record || values.model) {
    const ctx = servicesFor(rt);
    await ctx.models.checkAll();
    delegate = {
      complete: async (req: ModelRequest) => {
        const res = await ctx.modelGateway.chatCompletions(
          { householdId, memberId, engineId: values.engine ?? 'workbench' },
          {
            model: alias,
            stream: false,
            temperature: 0,
            messages: req.messages.map((m: ModelMessage) =>
              m.role === 'tool'
                ? { role: 'tool', tool_call_id: m.toolCallId ?? '', content: m.content }
                : { role: m.role, content: m.content },
            ),
            tools: req.tools.map((t: ModelToolSpec) => ({
              type: 'function',
              function: { name: t.name, description: t.description, parameters: t.parameters },
            })),
            tool_choice: 'auto',
          },
          { priority: 'batch', signal: AbortSignal.timeout(120_000) },
        );
        if (typeof res.body !== 'string' || res.status >= 400)
          throw new Error(`模型网关返回 HTTP ${res.status}`);
        const parsed = JSON.parse(res.body) as WorkbenchChatReply;
        const message = parsed.choices?.[0]?.message;
        const calls = (message?.tool_calls ?? [])
          .filter((c) => c.function?.name)
          .map((c, i) => ({
            id: c.id ?? `call_${i}`,
            name: c.function?.name ?? '',
            // 参数不是合法 JSON：交给执行器判 invalid_arguments，评测里照样会计进参数合法率
            args: toolArgs(c.function?.arguments ?? ''),
          }));
        return { text: message?.content ?? '', ...(calls.length > 0 ? { tool_calls: calls } : {}) };
      },
    };
  }

  const mode = delegate ? (values.record ? 'record' : 'online') : 'replay';
  console.log(
    `Work_Bench：${casesDir}\n模式=${mode}${values.replay ? `  录制=${values.replay}` : ''}${delegate ? `  模型=${alias}` : '（不联网）'}\n`,
  );

  const { report, needsRecording } = await runWorkbench({
    casesDir,
    fixturesDir,
    playbookDir,
    profile: values.profile === 'phone' ? 'phone' : 'home',
    only: values.only
      ?.split(',')
      .map((s) => s.trim())
      .filter((s) => s.length > 0),
    ...(values.replay ? { replay: values.replay } : {}),
    ...(values.record ? { record: values.record } : {}),
    ...(delegate ? { delegate, modelName: alias } : {}),
    onCase: (r: CaseReport, done: number, total: number) => {
      process.stdout.write(`${done}/${total} ${r.passed ? '✓' : '✗'} ${r.id}\n`);
    },
  });

  console.log('');
  console.log(renderReportText(report));
  if (needsRecording.length > 0) {
    console.log(
      `\n仍在吃脚本化轨迹的用例 ${needsRecording.length} 条（联网后可逐条 --record 换成真实模型回复）：\n  ${needsRecording.join('、')}`,
    );
  }
  if (values.report) {
    writeFileSync(values.report, JSON.stringify(report, null, 2), 'utf8');
    console.log(`\n报告已写入 ${values.report}`);
  }
  if (!report.ok) process.exitCode = 1;
}

/** 模型给的 arguments 字符串 → 参数对象。坏 JSON 返回空对象，由执行器如实判参数错误。 */
function toolArgs(raw: string | undefined): Record<string, unknown> {
  if (!raw || raw.trim() === '') return {};
  try {
    const v = JSON.parse(raw) as unknown;
    return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

function exportInboxCommand(rt: ReturnType<typeof openRuntime>, dir?: string): void {
  const cfg = rt.loaded.hearth.i1;
  const household = rt.store.households.getPrimary();
  if (!household) throw new HearthError('not_initialized', '还没有初始化家庭');
  const admin = rt.store.households.listMembers(household.id).find((m) => m.role === 'admin');
  const r = exportInbox(rt.store, household.id, dir ?? cfg.inboxDir, { authors: cfg.authors, ownerId: admin?.id ?? '', timezone: household.timezone });
  console.log(JSON.stringify(r));
}

async function backupCommand(
  rt: ReturnType<typeof openRuntime>,
  sub: string | undefined,
  arg: string | undefined,
): Promise<void> {
  const cfg = rt.loaded.hearth.backup;
  const dir = isAbsolute(cfg.dir) ? cfg.dir : join(rt.loaded.dataDir, cfg.dir);
  switch (sub) {
    case 'now': {
      const b = await backupDatabase(rt.store.db, dir, cfg.keep);
      console.log(`已备份：${b.path}（${(b.size / 1024).toFixed(0)} KB）`);
      return;
    }
    case 'list': {
      const list = listBackups(dir);
      if (list.length === 0) console.log(`没有备份（${dir}）`);
      for (const b of list)
        console.log(`${b.file}  ${(b.size / 1024).toFixed(0)} KB  ${b.createdAt}`);
      return;
    }
    case 'restore': {
      if (!arg)
        throw new HearthError(
          'missing_argument',
          '请提供备份文件名或路径（见 hearthd backup list）',
        );
      const path = isAbsolute(arg) ? arg : join(dir, basename(arg));
      // 恢复前关闭数据库；服务必须已经停止，否则运行中的进程仍持有旧库
      rt.close();
      const r = restoreDatabase(path, join(rt.loaded.dataDir, 'hearth.db'));
      console.log(
        `已从 ${path} 恢复。${r.previous ? `恢复前的数据库保留在 ${r.previous}。` : ''}\n请重新启动服务：hearthd serve`,
      );
      return;
    }
    default:
      throw new HearthError('unknown_command', '用法：hearthd backup now|list|restore <文件>');
  }
}

const ROLES = ['adult', 'teen', 'child', 'elder'] as const;

function memberCommand(
  rt: ReturnType<typeof openRuntime>,
  householdId: string,
  sub: string | undefined,
  arg: string | undefined,
  values: { label?: string; role?: string },
): void {
  switch (sub) {
    case 'list': {
      for (const m of rt.store.households.listMembers(householdId))
        console.log(`${m.id}  ${m.role.padEnd(6)}  ${m.name}`);
      return;
    }
    case 'add': {
      if (!values.label)
        throw new HearthError('missing_option', '请用 --label 指定称呼，例如 --label 老婆');
      const role = (values.role ?? 'adult') as (typeof ROLES)[number];
      if (!ROLES.includes(role))
        throw new HearthError('invalid_option', `--role 只能是 ${ROLES.join('|')}`);
      const { id } = rt.store.members.add(householdId, { name: values.label, role });
      console.log(`已添加成员 ${id}（${values.label}）。生成邀请码：hearthd member invite ${id}`);
      return;
    }
    case 'invite': {
      if (!arg)
        throw new HearthError('missing_argument', '请提供成员 ID（见 hearthd member list）');
      const m = rt.store.households.getMember(arg);
      if (!m || m.householdId !== householdId)
        throw new HearthError('not_found', `没有成员 ${arg}`);
      const { code, expiresAt } = rt.store.members.invite(householdId, arg);
      console.log(
        `${m.name} 的邀请码：${code}\n有效期至 ${expiresAt}，只能使用一次。在 App 配对页选择“用邀请码加入”输入即可。`,
      );
      return;
    }
    default:
      throw new HearthError('unknown_command', '用法：hearthd member list|add|invite');
  }
}
