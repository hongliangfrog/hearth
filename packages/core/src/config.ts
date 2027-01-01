import { readFileSync } from 'node:fs';
import { isAbsolute, resolve } from 'node:path';
import { parse as parseYaml } from 'yaml';
import { z } from 'zod';
import { HearthError } from './errors.js';
import { applyProfile, isPlainObject, readProfileFile } from './profile.js';

// ---------------------------------------------------------------------------
// hearth.yaml
// ---------------------------------------------------------------------------

const secretRef = z.string().regex(/^(env|vault):[A-Za-z_][A-Za-z0-9_]*$/, '应为 env:NAME');

/**
 * 可选的配置段：缺省或只剩注释（YAML 解析为 null）时使用默认值。
 * 保持输出类型为对象本身，便于下游使用。
 */
function section<T extends z.ZodTypeAny>(schema: T) {
  return z
    .union([schema, z.null()])
    .optional()
    .transform((v, ctx): z.output<T> => {
      const parsed = schema.safeParse(v ?? {});
      if (!parsed.success) {
        for (const issue of parsed.error.issues) ctx.addIssue(issue);
        return z.NEVER;
      }
      return parsed.data as z.output<T>;
    });
}

const engineOpenAiSchema = z.object({
  kind: z.literal('openai_compatible'),
  /** 引擎对外的 OpenAI 兼容接口地址，例如 Hermes API Server：http://127.0.0.1:8642/v1 */
  baseUrl: z.string().url(),
  apiKeyRef: secretRef.optional(),
  /** 请求中使用的模型名（引擎侧定义） */
  model: z.string().min(1),
  timeoutMs: z.number().int().positive().default(300_000),
  /** 每次请求携带的历史消息条数上限 */
  maxHistoryMessages: z.number().int().positive().default(40),
});

/**
 * DeepSeek Harness（docs/AGENT_RUNTIMES.md 第 3 章）：Hearth 以子进程启动 `dsh --profile <profile>`，
 * 通过 stdio JSON-RPC（dsh-sdk-protocol）驱动。
 */
const engineDshSchema = z.object({
  kind: z.literal('dsh'),
  /** dsh 可执行文件（PATH 中的命令名或绝对路径） */
  command: z.string().min(1).default('dsh'),
  /** SDK profile：sdk（带 dsh-base 的完整工具）或 sdk-minimal，也可以是自定义 profile */
  profile: z.string().min(1).default('sdk'),
  args: z.array(z.string()).default([]),
  /** dsh 的工作目录（它的工作区根目录）。相对路径以配置目录为基准 */
  cwd: z.string().default('../data/dsh-workspace'),
  /** DSH_HOME（profile、会话、插件所在目录）。相对路径以配置目录为基准 */
  home: z.string().optional(),
  /** initialize 的模型路由：provider 由 dsh 的 LLM 适配器定义，例如 deepseek-official 或自定义的 hearth */
  provider: z.string().min(1).default('deepseek-official'),
  model: z.string().min(1).default('deepseek-v4-flash'),
  reasoningEffort: z.string().min(1).optional(),
  maxTokens: z.number().int().positive().optional(),
  /** 传给 dsh 子进程的环境变量：值为密钥引用（env:NAME）或字面量。未列出的环境变量不会传递 */
  env: z.record(z.union([secretRef, z.string()])).default({}),
  timeoutMs: z.number().int().positive().default(600_000),
  maxHistoryMessages: z.number().int().positive().default(20),
  /**
   * 该引擎通过 /mcp 可见的工具名白名单（D3：降 token）。填了则只暴露列出的工具，
   * 其余工具不进入该引擎的提示词；不填表示暴露全部工具。内置 butler 不走 /mcp，恒用全量工具。
   */
  tools: z.array(z.string().min(1)).optional(),
});

/**
 * OpenDots（CopilotKit 的开源智能体工作台）作为可选引擎：Hearth 通过它的 CopilotKit
 * runtime（AG-UI 协议）无头驱动一个 Dot 跑一轮。OpenDots 是常驻 HTTP 服务（不同于 dsh
 * 的子进程），生命周期由 systemd 管，Hearth 只当客户端。会话续接靠 OpenDots 侧的 thread
 * （持久化在其 Intelligence 存储里），Hearth 把 threadId 记在 engine_session 表。
 *
 * 隐私护栏见 docs/ENGINE_INTEGRATION.md：模型必须指向 Hearth 模型网关、家庭工具必须走
 * Hearth MCP、OpenDots 自带的浏览器/shell/检索/记忆/学习/后台调度必须关闭、Intelligence
 * 必须本地自托管、telemetry 关闭、进程不能直连外网。
 */
const engineOpendotsSchema = z.object({
  kind: z.literal('opendots'),
  /** OpenDots 服务根地址，例如 http://127.0.0.1:8710（不含 runtime 路径） */
  baseUrl: z.string().url(),
  /** CopilotKit runtime 的挂载路径（OpenDots 默认 /api/copilotkit） */
  runtimePath: z.string().min(1).default('/api/copilotkit'),
  /** 充当这个大脑的 Dot / agent id（须存在于 OpenDots runtime 的 agents 中） */
  dot: z.string().min(1),
  /** OpenDots 服务侧的访问令牌引用（Bearer）；未开启鉴权时可不填 */
  apiKeyRef: secretRef.optional(),
  timeoutMs: z.number().int().positive().default(300_000),
  /** 每次请求携带的历史消息条数上限（仅续接不可用时用到） */
  maxHistoryMessages: z.number().int().positive().default(40),
  /**
   * 该引擎通过 /mcp 可见的工具名白名单（D3：降 token）。填了则只暴露列出的工具，
   * 其余不进入该引擎提示词；不填表示暴露全部工具。按 engineId 在 MCP 路由通用生效。
   */
  tools: z.array(z.string().min(1)).optional(),
});

/**
 * Hearth 内置引擎：在 Hearth 进程内完成工具调用循环，模型经模型网关，工具经执行管线。
 * 不依赖外部智能体框架，适合以云端强模型为主力的部署。
 */
const engineNativeSchema = z.object({
  kind: z.literal('native'),
  /** 模型网关的虚拟模型名（models.yaml 的 aliases） */
  model: z
    .string()
    .regex(/^hearth-[a-z0-9-]+$/)
    .default('hearth-auto'),
  /** 单轮对话中最多调用工具的轮数 */
  maxToolRounds: z.number().int().min(1).max(20).default(8),
  timeoutMs: z.number().int().positive().default(180_000),
  maxHistoryMessages: z.number().int().positive().default(30),
});

export const hearthConfigSchema = z.object({
  server: z
    .object({
      host: z.string().default('127.0.0.1'),
      port: z.number().int().min(1).max(65535).default(8700),
      /**
       * 引擎访问 Hearth 时使用的地址（用于生成接入提示）。
       * 引擎与 Hearth 在同一台机器上时就是 http://127.0.0.1:8700；在容器网络中则为 http://hearth:8700。
       */
      publicBaseUrl: z.string().url().optional(),
    })
    .default({}),
  /** 数据目录（数据库与文件）。相对路径以配置文件所在目录为基准。 */
  dataDir: z.string().default('../data'),
  /** 令牌签名密钥引用 */
  secretRef: secretRef.default('env:HEARTH_SECRET'),
  household: z
    .object({
      name: z.string().min(1).default('我的家'),
      ownerName: z.string().min(1).default('我'),
      /** IANA 时区，用于提醒与“今天”的计算 */
      timezone: z.string().default('Asia/Shanghai'),
    })
    .default({}),
  engines: z.object({
    default: z.string().min(1),
    /** 默认引擎不可用时，新会话使用的备用引擎 */
    fallback: z.string().min(1).optional(),
    providers: z.record(
      z.discriminatedUnion('kind', [
        engineOpenAiSchema,
        engineDshSchema,
        engineOpendotsSchema,
        engineNativeSchema,
      ]),
    ),
  }),
  privacy: z
    .object({
      /** 只允许 home / device 信任区的模型（断网或不信任云端时开启） */
      localOnly: z.boolean().default(false),
      /**
       * 未命中任何检测规则的用户消息视为什么级别。
       * 默认 private（拿不准就不出网）。改为 public 后，普通问题可以交给云端模型。
       */
      defaultUserSensitivity: z.enum(['public', 'private']).default('private'),
      /**
       * system 消息的处理方式。
       * 引擎（如 Hermes）的系统提示里通常带有它自己的用户记忆，所以默认按 private 处理。
       * 改为 inspect 则只按检测规则判断。
       */
      systemMessages: z.enum(['private', 'inspect']).default('private'),
    })
    .default({}),
  notify: section(
    z.object({
      ntfy: z
        .object({
          /** 自托管 ntfy 地址。不要使用公共服务，否则提醒内容会经过第三方。 */
          baseUrl: z.string().url(),
          topic: z.string().min(1),
          tokenRef: secretRef.optional(),
          /** 推送中是否包含提醒内容；关闭后只推送“你有新提醒”。 */
          includeContent: z.boolean().default(true),
        })
        .optional(),
    }),
  ),
  scheduler: z
    .object({
      intervalSeconds: z.number().int().min(5).default(30),
    })
    .default({}),
  /** 管家任务（后台交代的事，docs/GAP_ANALYSIS.md 3.1） */
  tasks: z
    .object({
      /** 执行任务的引擎；不设置时用默认引擎。建议设为 DeepSeek Harness */
      engine: z.string().min(1).optional(),
      maxConcurrent: z.number().int().min(1).max(4).default(1),
      timeoutMinutes: z.number().int().min(1).max(120).default(20),
    })
    .default({}),
  /** 管家每日复盘（docs/GAP_ANALYSIS.md 3.2）：默认关闭，建议在引擎为 DeepSeek Harness 或更强模型时开启 */
  review: z
    .object({
      enabled: z.boolean().default(false),
      /** 本地时间 HH:mm */
      at: z
        .string()
        .regex(/^([01]\d|2[0-3]):[0-5]\d$/)
        .default('21:30'),
    })
    .default({}),
  /** 自主管家（docs/STEWARD.md）：定时或有新情况时醒来，对照家庭目标自己判断做什么 */
  steward: z
    .object({
      enabled: z.boolean().default(false),
      /** 执行工作循环的引擎；不设置时用 tasks.engine 或默认引擎 */
      engine: z.string().min(1).optional(),
      maxRunsPerDay: z.number().int().min(1).max(48).default(12),
      minIntervalMinutes: z.number().int().min(5).max(240).default(20),
      burstObservations: z.number().int().min(1).max(100).default(8),
      /** 每日例行时刻（本地 HH:mm） */
      dailyAt: z
        .string()
        .regex(/^([01]\d|2[0-3]):[0-5]\d$/)
        .default('07:30'),
      /** 观察原文保留天数 */
      keepObservationsDays: z.number().int().min(1).max(365).default(30),
    })
    .default({}),
  /** 每日简报（R06 M4 / SPEC §5）：到点建后台任务，让引擎产出 3–6 张今日卡片 */
  brief: z
    .object({
      enabled: z.boolean().default(true),
      /** 本地时间 HH:mm，最多 4 个时段 */
      slots: z
        .array(z.string().regex(/^([01]\d|2[0-3]):[0-5]\d$/))
        .max(4)
        .default(['07:30', '20:30']),
    })
    .default({}),
  /** 网络搜索（需求 9.1）：不配置时 web_search 返回“未配置” */
  search: z
    .discriminatedUnion('provider', [
      z.object({
        provider: z.literal('searxng'),
        baseUrl: z.string().url(),
        language: z.string().max(10).optional(),
      }),
      z.object({
        provider: z.literal('tavily'),
        apiKeyRef: z.string().min(1),
        baseUrl: z.string().url().optional(),
      }),
    ])
    .optional(),
  /** 懂我的管家（需求 24、26–29）：主动发现、复盘、用户模型、多图 */
  mind: z
    .object({
      enabled: z.boolean().default(true),
      /** 思考用的模型别名（复盘、巡检、多图分析）；不存在时退回默认别名 */
      model: z.string().default('hearth-think'),
      /** 看图用的模型别名；不存在时只用手机 OCR */
      visionModel: z.string().default('hearth-vision'),
      patrolAt: z
        .string()
        .regex(/^([01]\d|2[0-3]):[0-5]\d$/)
        .default('04:00'),
      dailyAt: z
        .string()
        .regex(/^([01]\d|2[0-3]):[0-5]\d$/)
        .default('21:30'),
      weeklyAt: z
        .string()
        .regex(/^([01]\d|2[0-3]):[0-5]\d$/)
        .default('20:30'),
      monthlyAt: z
        .string()
        .regex(/^([01]\d|2[0-3]):[0-5]\d$/)
        .default('09:00'),
      /** 原图保留天数（转写结果长期保存） */
      mediaRetentionDays: z.number().int().min(1).max(365).default(30),
    })
    .default({}),
  /**
   * 运行位置（需求 1、3、14）：home = 家里主机；phone = 手机上的 Termux。
   * 两者代码相同，只有调度间隔、资源上限、嵌入来源不同（由配置档决定）。
   */
  runtime: z
    .object({
      kind: z.enum(['home', 'phone']).default('home'),
      /** 后台调度的间隔（秒）；手机档位用 15 分钟省电 */
      backgroundIntervalSeconds: z.number().int().min(5).max(3600).default(30),
      /** 内存软上限（MB），超过时暂停后台任务；0 表示不限制 */
      memoryLimitMb: z.number().int().min(0).default(0),
      /** 是否把已配对的家里主机的 MCP 工具并入（手机档位） */
      mergeHomeTools: z.boolean().default(false),
      /** 家里主机地址（mergeHomeTools 时使用） */
      homeUrl: z.string().url().optional(),
      homeTokenRef: secretRef.optional(),
      /** 本节点 ID（复制用）；不设置则自动生成 */
      nodeId: z
        .string()
        .regex(/^[A-Za-z0-9-]{3,24}$/)
        .optional(),
    })
    .default({}),
  /** 两个核心之间的复制（需求 17） */
  replication: z
    .object({
      enabled: z.boolean().default(false),
      /** 对端地址与令牌（访问令牌，作用域 repl） */
      peerUrl: z.string().url().optional(),
      peerTokenRef: secretRef.optional(),
      /** 推拉间隔（秒） */
      intervalSeconds: z.number().int().min(5).max(3600).default(30),
      /** 执行权租约时长（秒）：Hub 在线时由 Hub 执行，失联超时后 Edge 接管 */
      leaseSeconds: z.number().int().min(30).max(3600).default(300),
      /** hub：优先执行者；edge：Hub 失联时接管 */
      role: z.enum(['hub', 'edge']).default('hub'),
    })
    .default({}),
  /** 费用与预算（需求 18） */
  cost: z
    .object({
      /** 月度预算（元），0 表示不限制 */
      monthlyBudgetCny: z.number().min(0).default(0),
      /** 每百万 token 单价（元）：按模型 ID 配置；没配的模型按 0 计 */
      prices: z
        .record(z.object({ inputPerM: z.number().min(0), outputPerM: z.number().min(0) }))
        .default({}),
    })
    .default({}),
  /** 放手档位的默认值（需求 12）：0 只问不做 … 5 全自动（硬限制除外） */
  autonomy: z
    .object({
      defaultLevel: z.number().int().min(0).max(5).default(2),
      /** 按类别覆盖，例如 { reminder: 4, finance: 1 } */
      levels: z.record(z.number().int().min(0).max(5)).default({}),
    })
    .default({}),
  /** 本地备份（docs/CAPABILITY_GAPS.md 12）：每天一次在线备份，保留最近 keep 份 */
  /**
   * 契约 I1：每天把手机副本里适合学习的内容导出到 ai_faminy_llm 的 inbox（系统收敛 P3）。
   * authors：成员 id → ai_faminy_llm 的作者 id；键 owner 代表管理员。没映射的成员不导出。
   */
  i1: z
    .object({
      enabled: z.boolean().default(false),
      inboxDir: z.string().default('/data/family_ai/raw/inbox'),
      authors: z.record(z.string().regex(/^[a-z0-9_]{1,32}$/)).default({}),
      /** 本地时间 HH:mm，在 ai_faminy_llm 夜间链路（默认 03:00）之前 */
      at: z.string().regex(/^\d{2}:\d{2}$/).default('02:30'),
    })
    .default({}),
  backup: z
    .object({
      enabled: z.boolean().default(true),
      /** 备份目录；相对路径相对数据目录。建议指向另一块盘或 NAS */
      dir: z.string().default('backups'),
      keep: z.number().int().min(1).max(90).default(7),
      /** 本地时间 HH:mm */
      at: z
        .string()
        .regex(/^([01]\d|2[0-3]):[0-5]\d$/)
        .default('03:30'),
    })
    .default({}),
});

export type HearthConfig = z.infer<typeof hearthConfigSchema>;
export type EngineProviderConfig = HearthConfig['engines']['providers'][string];

// ---------------------------------------------------------------------------
// models.yaml
// ---------------------------------------------------------------------------

const zoneSchema = z.enum(['home', 'device', 'self_remote', 'cloud']);

const providerSchema = z.object({
  id: z.string().regex(/^[a-z0-9][a-z0-9-]*$/),
  kind: z.literal('openai_compatible'),
  baseUrl: z.string().url(),
  zone: zoneSchema,
  /**
   * self_remote 默认按 cloud 处理。只有确认服务器完全由你控制且链路加密时，才设为 true。
   */
  trustedAsHome: z.boolean().default(false),
  /**
   * 主人明确同意：允许这个云端来源处理含个人信息的内容（secret 仍会打码）。
   * 用于家里没有足够强的模型、以云端模型为主力的情况。所有请求照常写审计与出网记录。
   */
  allowPrivate: z.boolean().default(false),
  apiKeyRef: secretRef.optional(),
  /** 同时处理的请求数。家里单块显卡通常为 1。 */
  concurrency: z.number().int().min(1).default(1),
  timeoutMs: z.number().int().positive().default(180_000),
  /** 每月 token 上限（输入 + 输出），超出后该来源不再参与路由 */
  monthlyTokenBudget: z.number().int().positive().optional(),
  wakeOnLan: z
    .object({
      mac: z.string().regex(/^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$/),
      broadcast: z.string().default('255.255.255.255'),
      port: z.number().int().default(9),
    })
    .optional(),
});

const modelSchema = z.object({
  id: z.string().regex(/^[a-z0-9][a-z0-9-]*$/),
  provider: z.string(),
  /** 上游实际的模型名 */
  name: z.string().min(1),
  caps: z
    .object({
      tools: z.boolean().default(false),
      vision: z.boolean().default(false),
      /** 文本嵌入模型（/embeddings），用于语义记忆；不参与对话路由 */
      embedding: z.boolean().default(false),
      ctx: z.number().int().positive().default(8192),
    })
    .default({}),
  /** 调用时合并进请求体的额外参数（例如千问的 enable_thinking: false） */
  extraBody: z.record(z.unknown()).default({}),
});

export const modelsConfigSchema = z
  .object({
    providers: z.array(providerSchema).min(1),
    models: z.array(modelSchema).min(1),
    aliases: z.record(
      z.string().regex(/^hearth-[a-z0-9-]+$/),
      z.object({ prefer: z.array(z.string()).min(1) }),
    ),
    defaultAlias: z.string().default('hearth-auto'),
  })
  .superRefine((cfg, ctx) => {
    const providerIds = new Set(cfg.providers.map((p) => p.id));
    const modelIds = new Set(cfg.models.map((m) => m.id));
    for (const m of cfg.models) {
      if (!providerIds.has(m.provider)) {
        ctx.addIssue({ code: 'custom', message: `模型 ${m.id} 引用了不存在的来源 ${m.provider}` });
      }
    }
    for (const [alias, def] of Object.entries(cfg.aliases)) {
      for (const id of def.prefer) {
        if (!modelIds.has(id)) {
          ctx.addIssue({ code: 'custom', message: `别名 ${alias} 引用了不存在的模型 ${id}` });
        }
      }
    }
    if (!(cfg.defaultAlias in cfg.aliases)) {
      ctx.addIssue({ code: 'custom', message: `defaultAlias ${cfg.defaultAlias} 未定义` });
    }
  });

export type ModelsConfig = z.infer<typeof modelsConfigSchema>;
export type ProviderConfig = ModelsConfig['providers'][number];
export type ModelConfig = ModelsConfig['models'][number];

// ---------------------------------------------------------------------------
// 加载
// ---------------------------------------------------------------------------

function loadYaml<T>(path: string, schema: z.ZodType<T, z.ZodTypeDef, unknown>): T {
  let raw: string;
  try {
    raw = readFileSync(path, 'utf8');
  } catch (err) {
    throw new HearthError('config_not_found', `无法读取配置文件：${path}`, 500, { cause: err });
  }
  const result = schema.safeParse(parseYaml(raw));
  if (!result.success) {
    const issues = result.error.issues
      .map((i) => `  - ${i.path.join('.') || '(根)'}：${i.message}`)
      .join('\n');
    throw new HearthError('config_invalid', `配置文件 ${path} 校验失败：\n${issues}`, 500);
  }
  return result.data;
}

/** 读取 hearth.yaml，叠加配置档（深合并）后再校验。 */
function loadYamlWithProfile<T>(
  path: string,
  configDir: string,
  profile: string,
  schema: z.ZodType<T, z.ZodTypeDef, unknown>,
): T {
  let raw: string;
  try {
    raw = readFileSync(path, 'utf8');
  } catch (err) {
    throw new HearthError('config_not_found', `无法读取配置文件：${path}`, 500, { cause: err });
  }
  const base = parseYaml(raw) as unknown;
  const merged = applyProfile(
    isPlainObject(base) ? base : {},
    profile,
    readProfileFile(configDir, profile),
  );
  const result = schema.safeParse(merged);
  if (!result.success) {
    const issues = result.error.issues
      .map((i) => `  - ${i.path.join('.') || '(根)'}：${i.message}`)
      .join('\n');
    throw new HearthError(
      'config_invalid',
      `配置 ${path} + 配置档 ${profile} 校验失败：\n${issues}`,
      500,
    );
  }
  return result.data;
}

export interface LoadedConfig {
  hearth: HearthConfig;
  models: ModelsConfig;
  /** 解析后的绝对数据目录 */
  dataDir: string;
  configDir: string;
}

export function loadConfig(configDir: string, options: { profile?: string } = {}): LoadedConfig {
  const dir = resolve(configDir);
  const profile = options.profile ?? process.env['HEARTH_PROFILE'];
  const hearth = profile
    ? loadYamlWithProfile(resolve(dir, 'hearth.yaml'), dir, profile, hearthConfigSchema)
    : loadYaml(resolve(dir, 'hearth.yaml'), hearthConfigSchema);
  const models = loadYaml(resolve(dir, 'models.yaml'), modelsConfigSchema);

  if (!(hearth.engines.default in hearth.engines.providers)) {
    throw new HearthError('config_invalid', `engines.default（${hearth.engines.default}）未定义`);
  }
  if (hearth.tasks.engine && !(hearth.tasks.engine in hearth.engines.providers)) {
    throw new HearthError('config_invalid', `tasks.engine（${hearth.tasks.engine}）未定义`);
  }
  if (hearth.engines.fallback && !(hearth.engines.fallback in hearth.engines.providers)) {
    throw new HearthError('config_invalid', `engines.fallback（${hearth.engines.fallback}）未定义`);
  }

  // 容器部署时由环境变量覆盖监听地址（配置目录以只读方式挂载）
  const hostOverride = process.env['HEARTH_LISTEN_HOST'];
  if (hostOverride) hearth.server.host = hostOverride;

  const dataDir = isAbsolute(hearth.dataDir) ? hearth.dataDir : resolve(dir, hearth.dataDir);
  return { hearth, models, dataDir, configDir: dir };
}

/** 配置目录：优先读取环境变量 HEARTH_CONFIG_DIR，否则为当前工作目录下的 config/。 */
export function defaultConfigDir(): string {
  return process.env['HEARTH_CONFIG_DIR'] ?? resolve(process.cwd(), 'config');
}
