import type { Db } from './db.js';
import { AuditRepo } from './repos/audit.js';
import {
  FeedbackRepo,
  FinanceRepo,
  MatterRepo,
  NudgeRepo,
  PresenceRepo,
  SignalRepo,
} from './repos/butler.js';
import {
  CapabilityScoreRepo,
  GoalOverrideRepo,
  MatterGoalRepo,
  OnboardingRepo,
  ProfileRepo,
} from './repos/goals.js';
import { ConversationRepo } from './repos/conversations.js';
import { CardRepo } from './repos/cards.js';
import { AdviceRepo } from './repos/advice.js';
import { LifeEventRepo } from './repos/life-events.js';
import { FactRepo } from './repos/facts.js';
import { SuggestionRepo } from './repos/suggestions.js';
import { ExecRepo } from './repos/exec.js';
import { HouseholdRepo } from './repos/households.js';
import { BudgetRepo, CalendarRepo, MemberRepo } from './repos/everyday.js';
import { JournalRepo } from './repos/journal.js';
import { TaskRepo } from './repos/tasks.js';
import { MemoryRepo } from './repos/memories.js';
import { OutboxRepo } from './repos/outbox.js';
import { RoutineRepo } from './repos/routines.js';
import { PendingActionRepo } from './repos/pending.js';
import { PlanRepo } from './repos/plans.js';
import {
  DeviceCommandRepo,
  DeviceManifestRepo,
  GrantRepo,
  ObservationRepo,
  StewardRepo,
} from './repos/steward.js';
import { ReminderRepo } from './repos/reminders.js';
import { ActionFeedbackRepo } from './repos/feedback.js';
import { SettingsRepo } from './repos/settings.js';
import { SyncOpRepo } from './repos/sync.js';
import { PhoneHubRepo } from './repos/phone-hub.js';
import { TokenRepo } from './repos/tokens.js';
import {
  AutonomyRepo,
  EngineHealthRepo,
  EngineSessionRepo,
  LeaseRepo,
  ModelUsageRepo,
  PlaybookRepo,
  ReminderFireRepo,
} from './repos/ext.js';
import {
  DecisionMemoRepo,
  DeviceUsageRepo,
  IdempotencyRepo,
  InsightRepo,
  MediaRepo,
  ReviewRepo,
  SkillStateRepo,
  TraceRepo,
  UserTraitRepo,
} from './repos/mind.js';

export { openDatabase, openReadonlyDatabase, migrate, ALL_MIGRATIONS } from './db.js';
export type { Db } from './db.js';
export {
  ftsAvailable,
  namedPrefixOf,
  normalizeArgs,
  openNodeDb,
  openSqlite,
  sqliteBackend,
  withoutFts,
  NodeDb,
} from './sqlite.js';
export type { OpenOptions, SqlRunResult, SqlStatement, SqliteBackend, SqliteDb } from './sqlite.js';
export * from './backup.js';
export * from './events.js';
export * from './repos/audit.js';
export * from './repos/butler.js';
export * from './repos/goals.js';
export * from './repos/conversations.js';
export * from './repos/cards.js';
export * from './repos/advice.js';
export * from './repos/life-events.js';
export * from './repos/facts.js';
export * from './repos/suggestions.js';
export * from './repos/exec.js';
export * from './repos/phone-hub.js';
export * from './repos/households.js';
export * from './repos/everyday.js';
export * from './repos/journal.js';
export * from './repos/tasks.js';
export * from './repos/memories.js';
export * from './repos/outbox.js';
export * from './repos/pending.js';
export * from './repos/steward.js';
export * from './repos/routines.js';
export * from './repos/plans.js';
export * from './repos/reminders.js';
export * from './repos/feedback.js';
export * from './repos/settings.js';
export * from './repos/sync.js';
export * from './repos/mind.js';
export * from './repos/ext.js';
export * from './replication.js';
export * from './repos/tokens.js';

/** 所有 Repository 的集合，由应用启动时创建并注入到各模块。 */
export interface Store {
  db: Db;
  households: HouseholdRepo;
  tokens: TokenRepo;
  memories: MemoryRepo;
  reminders: ReminderRepo;
  conversations: ConversationRepo;
  cards: CardRepo;
  advice: AdviceRepo;
  pending: PendingActionRepo;
  audit: AuditRepo;
  settings: SettingsRepo;
  signals: SignalRepo;
  matters: MatterRepo;
  nudges: NudgeRepo;
  feedback: FeedbackRepo;
  presence: PresenceRepo;
  finance: FinanceRepo;
  goalOverrides: GoalOverrideRepo;
  capabilityScores: CapabilityScoreRepo;
  matterGoals: MatterGoalRepo;
  profile: ProfileRepo;
  onboarding: OnboardingRepo;
  journal: JournalRepo;
  tasks: TaskRepo;
  budgets: BudgetRepo;
  calendar: CalendarRepo;
  members: MemberRepo;
  outbox: OutboxRepo;
  observations: ObservationRepo;
  grants: GrantRepo;
  deviceManifests: DeviceManifestRepo;
  deviceCommands: DeviceCommandRepo;
  steward: StewardRepo;
  plans: PlanRepo;
  routines: RoutineRepo;
  actionFeedback: ActionFeedbackRepo;
  syncOps: SyncOpRepo;
  // 懂我的管家（迁移 v15）
  idempotency: IdempotencyRepo;
  traits: UserTraitRepo;
  memos: DecisionMemoRepo;
  insights: InsightRepo;
  reviews: ReviewRepo;
  media: MediaRepo;
  traces: TraceRepo;
  deviceUsage: DeviceUsageRepo;
  skills: SkillStateRepo;
  // R05（迁移 v16–v20）
  engineSessions: EngineSessionRepo;
  engineHealth: EngineHealthRepo;
  autonomy: AutonomyRepo;
  modelUsage: ModelUsageRepo;
  playbooks: PlaybookRepo;
  leases: LeaseRepo;
  reminderFires: ReminderFireRepo;
  // E3–E6（迁移 v24–v29）
  lifeEvents: LifeEventRepo;
  facts: FactRepo;
  suggestions: SuggestionRepo;
  exec: ExecRepo;
  // 系统收敛 P2（迁移 v30）：手机副本与加密备份
  phoneHub: PhoneHubRepo;
}

export function createStore(db: Db, secret: string): Store {
  return {
    db,
    households: new HouseholdRepo(db),
    tokens: new TokenRepo(db, secret),
    memories: new MemoryRepo(db),
    reminders: new ReminderRepo(db),
    conversations: new ConversationRepo(db),
    cards: new CardRepo(db),
    advice: new AdviceRepo(db),
    pending: new PendingActionRepo(db),
    audit: new AuditRepo(db),
    settings: new SettingsRepo(db),
    signals: new SignalRepo(db),
    matters: new MatterRepo(db),
    nudges: new NudgeRepo(db),
    feedback: new FeedbackRepo(db),
    presence: new PresenceRepo(db),
    finance: new FinanceRepo(db),
    goalOverrides: new GoalOverrideRepo(db),
    capabilityScores: new CapabilityScoreRepo(db),
    matterGoals: new MatterGoalRepo(db),
    profile: new ProfileRepo(db),
    onboarding: new OnboardingRepo(db),
    journal: new JournalRepo(db),
    tasks: new TaskRepo(db),
    budgets: new BudgetRepo(db),
    calendar: new CalendarRepo(db),
    members: new MemberRepo(db),
    outbox: new OutboxRepo(db),
    observations: new ObservationRepo(db),
    grants: new GrantRepo(db),
    deviceManifests: new DeviceManifestRepo(db),
    deviceCommands: new DeviceCommandRepo(db),
    steward: new StewardRepo(db),
    plans: new PlanRepo(db),
    routines: new RoutineRepo(db),
    actionFeedback: new ActionFeedbackRepo(db),
    syncOps: new SyncOpRepo(db),
    idempotency: new IdempotencyRepo(db),
    traits: new UserTraitRepo(db),
    memos: new DecisionMemoRepo(db),
    insights: new InsightRepo(db),
    reviews: new ReviewRepo(db),
    media: new MediaRepo(db),
    traces: new TraceRepo(db),
    deviceUsage: new DeviceUsageRepo(db),
    skills: new SkillStateRepo(db),
    engineSessions: new EngineSessionRepo(db),
    engineHealth: new EngineHealthRepo(db),
    autonomy: new AutonomyRepo(db),
    modelUsage: new ModelUsageRepo(db),
    playbooks: new PlaybookRepo(db),
    leases: new LeaseRepo(db),
    reminderFires: new ReminderFireRepo(db),
    lifeEvents: new LifeEventRepo(db),
    facts: new FactRepo(db),
    suggestions: new SuggestionRepo(db),
    exec: new ExecRepo(db),
    phoneHub: new PhoneHubRepo(db),
  };
}
