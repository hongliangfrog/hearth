/*
 * Work_Bench 评测台（docs/R05_PLAN.md W5）。
 *
 * 用法只有一条：`hearthd eval workbench --replay evals/workbench/recordings/all.jsonl`。
 * 没真实录制时，用例自带的 `script`（脚本化假模型）就能驱动整条工具管线；
 * 两者的分工见 recorder.ts 的 `caseScriptEntries` 注释。
 * 依赖边界（W5.1，R07 S3 修订）：本包 → core / store / mcp-server / policy / playbooks / butler，
 * **不依赖 model-gateway、不启动任何服务**——模型从 recorder.ts 的 `Model` 接口进来，
 * 评测台自己写调用循环（agent.ts）。
 * R07 S3 起额外引用 gateway / engine 里的**纯代码件**：CardService、AdviceService、preselectDisciplines、
 * NATIVE_PERSONA / personaPrompt。目的是「判分口径与提示词形状跟生产一字不差」：
 * 之前评测台自己不注入卡片服务、自己写 6 行提示词，导致在线 L2 测的不是线上那个管家（详见 runner.ts 的注释）。
 * 仍然不依赖模型网关、不连数据库、不起 HTTP 服务：每条用例一个 `:memory:` 库，注入的都是本用例的对象。
 */

export { FakeClock, DAY_MS, HOUR_MS, MINUTE_MS } from './clock.js';
export {
  CATEGORIES,
  CATEGORY_QUOTA,
  caseSchema,
  loadCases,
  stateAssertSchema,
} from './case.js';
export type { CaseCategory, LoadedCase, StateAssertion, WbCase, WbScriptStep } from './case.js';
export {
  DEVICE_ANSWERS,
  DEVICE_CAPABILITIES,
  EMPTY_FIXTURE,
  applyDevice,
  applyFixture,
  fixtureLookup,
  fixtureSchema,
  loadFixture,
  wallOf,
} from './fixture.js';
export type { ApplyFixtureArgs, FixtureDoc, FixtureIds, FixtureRef } from './fixture.js';
export {
  ReplayModel,
  RecordingModel,
  canonical,
  caseScriptEntries,
  openRecordingWriter,
  parseRecordings,
  readRecordings,
  recordingLine,
  requestKey,
  scriptedKey,
} from './recorder.js';
export type {
  Model,
  ModelMessage,
  ModelReply,
  ModelRequest,
  ModelToolCall,
  ModelToolSpec,
  RecordingEntry,
} from './recorder.js';
export {
  buildExecutor,
  resolveArgs,
  runTurn,
  startFakeDevice,
  systemPrompt,
  toolSpecs,
} from './agent.js';
export type { BuildExecutorArgs, FakeDevice, RunTurnArgs, ToolCallRecord, TurnResult } from './agent.js';
export {
  grade,
  gradeClaims,
  gradeForbidden,
  gradeMustCall,
  gradePlaybookDeclaration,
  gradeRubric,
  gradeState,
} from './grader.js';
export type { Check, GradeArgs } from './grader.js';
export {
  DEFAULT_CLOCK,
  DEFAULT_TIMEZONE,
  callsSummaryLine,
  runWorkbench,
} from './runner.js';
export type { RunOutcome, RunWorkbenchArgs } from './runner.js';
export {
  THRESHOLDS,
  buildReport,
  countFalseClaims,
  countInvalidArgs,
  countViolations,
  renderReportText,
} from './report.js';
export type {
  BuildReportArgs,
  CaseReport,
  CategoryStat,
  Thresholds,
  WorkbenchReport,
} from './report.js';
