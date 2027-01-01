import type {
  InsightEngine,
  ProactiveEngine,
  RhythmPlanner,
  SelfCheck,
  SignalIngestor,
  SmartExtractor,
} from '@hearth/butler';
import type { HearthConfig, Logger } from '@hearth/core';
import type { CapabilityRegistry, GoalService } from '@hearth/goals';
import type { EngineRegistry, EngineSupervisor } from '@hearth/engine';
import type { ToolExecutor } from '@hearth/mcp-server';
import type { ModelGateway, ModelRegistry } from '@hearth/model-gateway';
import type { Notifier } from '@hearth/notify';
import type { BackupInfo, Household, Store } from '@hearth/store';
import type { ConversationService } from './conversation.js';
import type { ActiveTurns } from './active-turns.js';
import type { CardService } from './cards/service.js';
import type { AdviceService } from './advice/service.js';
import type { BriefComposer } from './cards/composer.js';
import type { AutonomyService } from './autonomy.js';
import type { MediaPipeline } from './media.js';
import type { MindService } from './mind.js';
import type { ReplicationService } from './replication.js';
import type { PlaybookService } from '@hearth/playbooks';
import type { TaskRunner } from './tasks.js';
import type { FactService } from './facts/service.js';
import type { SuggestionService } from './rank/service.js';
import type { ExecService } from './exec/service.js';

/** 应用级依赖容器，在启动时组装一次，注入到各路由。 */
export interface AppContext {
  config: HearthConfig;
  household: Household;
  store: Store;
  logger: Logger;
  models: ModelRegistry;
  modelGateway: ModelGateway;
  tools: ToolExecutor;
  engines: EngineRegistry;
  conversations: ConversationService;
  /** 卡片呈现服务（R06 M3）：校验→净化→静默→合并→限量→入库 */
  cards: CardService;
  /** 专家建议服务（R06 M7）：因需 ctx 自身，在 AppContext 组装后回填；未注入时 advice 路由返回 503 */
  advice?: AdviceService;
  /** 每日简报编排（R06 M4）：到点建 kind='brief' 后台任务，同时段只建一次。因需 ctx 自身，在 ctx 组装后回填 */
  brief?: BriefComposer;
  /** 正在进行的轮次（外部引擎 MCP 回调补全会话 / 来源 / 幂等键） */
  turns?: ActiveTurns;
  /** 管家任务（后台执行） */
  tasks: TaskRunner;
  /** 执行任务的引擎 */
  taskEngine(): string;
  notifier: Notifier;
  /** 管家：目标、能力、信号接入、主动引擎 */
  butler: {
    goals: GoalService;
    capabilities: CapabilityRegistry;
    ingestor: SignalIngestor;
    engine: ProactiveEngine;
    rhythm: RhythmPlanner;
    insights: InsightEngine;
    /** 自检（docs/CAPABILITY_GAPS.md 12） */
    selfCheck: SelfCheck;
    /** 模型兜底抽取：规则认不出的随手交代细化为结构化事务（可选） */
    smart?: SmartExtractor;
  };
  /**
   * 家里的机器人（契约 I4，系统收敛 P4）：经技能网关调 kiro_ai_robots 的 MCP 服务（skill id = robot）。
   * 没配置机器人技能时为 undefined，/api/v1/robot/* 返回 503。
   */
  robot?: {
    available(): boolean;
    call(tool: string, args: Record<string, unknown>): Promise<{ isError: boolean; text: string }>;
  };
  /** 本地备份：未启用时为 undefined */
  backups?: {
    dir: string;
    run(): Promise<BackupInfo>;
    list(): BackupInfo[];
  };
  /** 语义记忆的向量服务（配置了嵌入模型时存在；与 MCP memory_search 同一实例） */
  embeddings?: {
    model: string;
    embed(
      text: string,
      scope: { householdId: string; memberId: string },
    ): Promise<number[] | undefined>;
  };
  /** E3 事实层服务（未注入时相关路由返回 503） */
  facts?: FactService;
  /** E4 候选池与排序 */
  rank?: SuggestionService;
  /** E6 执行编排 */
  exec?: ExecService;
  /** 懂我的管家（需求 24、26–29）：主动发现、复盘、多图；未启用时为 undefined */
  mind?: {
    service: MindService;
    media: MediaPipeline;
  };
  /** 放手档位服务（需求 12）；不注入时按默认规则 */
  autonomy?: AutonomyService;
  /** 剧本服务（需求 8）；不注入时 playbook 工具返回“未启用” */
  playbooks?: PlaybookService;
  /**
   * 引擎监督（需求 2.1–2.3）：诊断页读它的连续失败次数与是否已改走备用引擎。
   * 未注入时对话不受监督（评测台、单测）。
   */
  supervisor?: EngineSupervisor;
  /** 多端复制与执行权租约（需求 17）；未启用时为 undefined */
  replication?: ReplicationService;
  /** 自主管家（docs/STEWARD.md）；未启用时 enabled 为 false */
  steward?: {
    enabled: boolean;
    workbench(scope: { householdId: string; memberId: string }): string;
    run(scope: { householdId: string; memberId: string }, trigger: string): Promise<void>;
  };
  /** 当前是否处于“仅本地”模式（配置默认值 + 运行时设置） */
  localOnly(): boolean;
  /** 当前默认引擎 */
  defaultEngine(): string;
}
