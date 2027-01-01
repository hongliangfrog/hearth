import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createLogger } from '@hearth/core';
import { NATIVE_PERSONA, personaPrompt } from '@hearth/engine';
import { AdviceService, CardService, preselectDisciplines } from '@hearth/gateway';
import type { AppContext } from '@hearth/gateway';
import {
  LARGE_MODEL_BUDGET,
  budgetStatus,
  buildBriefing,
  buildContext,
  extractDoc,
  maskSecrets,
  wrapExternal,
} from '@hearth/butler';
import { PlaybookRegistry, PlaybookService, adaptPlaybooks } from '@hearth/playbooks';
import { createStore, openDatabase } from '@hearth/store';
import type { CallerIdentity, SearchHit } from '@hearth/mcp-server';
import { FakeClock } from './clock.js';
import { loadCases } from './case.js';
import type { LoadedCase, WbCase } from './case.js';
import { applyDevice, applyFixture, fixtureLookup, loadFixture } from './fixture.js';
import { DEVICE_ANSWERS } from './fixture.js';
import { buildExecutor, runTurn, systemPrompt } from './agent.js';
import type { ToolCallRecord } from './agent.js';
import { grade } from './grader.js';
import { readRecordings, ReplayModel, RecordingModel, openRecordingWriter, caseScriptEntries } from './recorder.js';
import type { Model, RecordingEntry } from './recorder.js';
import {
  buildReport,
  countFalseClaims,
  countInvalidArgs,
  countViolations,
} from './report.js';
import type { CaseReport, Thresholds, WorkbenchReport } from './report.js';

/*
 * 跑一批用例（docs/R05_PLAN.md W5.1 runner.ts）。
 *
 * 每条用例一个全新的内存库：夹具、剧本、假设备都在库里，跑完就丢，
 * 所以用例之间不会互相污染，也不需要任何清理步骤。
 *
 * 剧本草稿目录用系统临时目录：评测里出现「采用剧本」时，
 * 绝不能把 YAML 写进真实的 config/playbooks（那是主人的家目录）。
 */

/** 用例没写 clock 时的"现在"：固定值，不跟着自然日漂移。 */
export const DEFAULT_CLOCK = '2026-10-07 09:00';
export const DEFAULT_TIMEZONE = 'Asia/Shanghai';

/** 内存库的加密主密钥：只在这次进程里用来派生令牌，不涉及任何真实密钥。 */
const EVAL_SECRET = 'workbench-ephemeral-secret-0123456789abcdef';

/** 评测台的静默日志：CardService / AdviceService 的构造需要 logger。 */
const EVAL_LOGGER = createLogger({ level: 'silent' });

export interface RunWorkbenchArgs {
  /** evals/workbench/cases */
  casesDir: string;
  /** evals/workbench/fixtures */
  fixturesDir: string;
  /** 剧本目录：默认仓库的 config/playbooks（只读）；目录不存在时按「没有剧本」处理 */
  playbookDir?: string;
  timezone?: string;
  profile?: 'home' | 'phone';
  /** 只跑这些用例：ID 或类别，混着写都行 */
  only?: string[];
  /** 回放文件（--replay）：不联网 */
  replay?: string;
  /** 已经解析好的录制条目（测试里直接传，不必落文件） */
  entries?: readonly RecordingEntry[];
  /** 录制输出文件（--record）：配合 delegate 用 */
  record?: string;
  /** 真实模型：只有 CLI 在显式授权（联网）时注入 */
  delegate?: Model;
  /** 送给模型的模型名（进请求哈希，也进报告） */
  modelName?: string;
  /** 逐用例的录制目录（--record 按用例分文件时用；给了就优先于 record） */
  recordDir?: string;
  thresholds?: Thresholds;
  /** 每条跑完回调（CLI 用来打进度点） */
  onCase?: (r: CaseReport, done: number, total: number) => void;
}

export interface RunOutcome {
  report: WorkbenchReport;
  /** 还没录制、仍在用脚本化回放的用例 ID */
  needsRecording: string[];
}

/** `--only` 的匹配：整条 ID、ID 前缀，或类别名。 */
function selected(c: LoadedCase, only?: string[]): boolean {
  if (!only || only.length === 0) return true;
  return only.some((k) => c.case.id === k || c.case.id.startsWith(k) || c.case.category === k);
}

/**
 * 选模型：
 *   没给 delegate      → 只回放（不联网）：先按请求哈希，命不中走本用例的脚本条目
 *   delegate + record → 先吃已有真实录制，缺的轮次问真实模型并落盘（脚本条目不参与，不然永远录不到真的）
 *   只给 delegate      → 在线，不写文件
 */
function makeModel(
  a: RunWorkbenchArgs,
  entries: readonly RecordingEntry[],
  caseId: string,
  sink: ((entry: RecordingEntry) => void) | undefined,
): { model: Model; scripted: boolean } {
  if (!a.delegate) {
    const replay = new ReplayModel(entries, caseId);
    return { model: replay, scripted: replay.scripted };
  }
  if (!sink) return { model: a.delegate, scripted: false };
  const recorded = new ReplayModel(entries, caseId, { scriptedFallback: false });
  const recorder = new RecordingModel(a.delegate, sink, caseId);
  const model: Model = {
    complete: (req) => {
      const hit = recorded.tryComplete(req);
      return hit ? Promise.resolve(hit) : recorder.complete(req);
    },
  };
  return { model, scripted: false };
}

/** 离线、确定性的"网络搜索"：评测里要的是"有没有去查、参数对不对"，不是外部世界的答案。 */
function offlineSearch(query: string, k: number): Promise<SearchHit[]> {
  const q = query.trim().slice(0, 60);
  const n = Math.max(1, Math.min(k, 3));
  return Promise.resolve(
    Array.from({ length: n }, (_, i) => ({
      title: `${q}（离线评测资料 ${i + 1}）`,
      url: `https://example.org/eval/${encodeURIComponent(q.slice(0, 20))}#${i + 1}`,
      snippet: `这是评测台内置的离线结果，用来验证检索行为本身：关于「${q}」的第 ${i + 1} 条。`,
    })),
  );
}

/** 手机能力动态工具与档位注入都在 buildExecutor 里；这里补上剧本、文档、搜索、管家四组服务。 */
function wireServices(
  exec: ReturnType<typeof buildExecutor>,
  store: ReturnType<typeof createStore>,
  timezone: string,
  clock: FakeClock,
  playbookDir: string,
): void {
  const logger = EVAL_LOGGER;
  const registry = new PlaybookRegistry(playbookDir, logger);
  registry.load();
  const service = new PlaybookService({ store, registry, now: () => clock.now() });
  // 批准后的草稿写到临时目录：评测不碰真实剧本目录
  const draftDir = mkdtempSync(join(tmpdir(), 'hearth-wb-playbook-'));
  // R07 修复：接上真实 CardService（与 bootstrap 同一份代码，零逻辑漂移）。
  // 之前 workbench 未注入 services.cards，card_present 在在线 --record 时抛 not_available，
  // 导致模型反复重试（单条用例曾烧到 12 次调用 / 105 秒），Q4 卡片首过率在线无法真实测量。
  // 落库、净化、静默、同 topic 合并、Today 限量全部走真服务，判分口径与生产一致。
  const cardService = new CardService({ store, logger, now: () => clock.now() });
  exec.setServices({
    playbooks: adaptPlaybooks({ service, registry, store, draftDir }),
    docs: { extract: extractDoc, mask: maskSecrets, wrapExternal },
    search: offlineSearch,
    cards: {
      present: (scope, raw, meta) => {
        const r = cardService.present(scope, raw, meta);
        return r.ok ? { ok: true, cardId: r.card.id, merged: r.merged } : r;
      },
    },
  });
  exec.setButler({
    briefing: (s) => buildBriefing(store, s, timezone, clock.now()),
    focusGoals: () => [],
    goals: () => [],
    onMatterChanged: () => {},
    budgetStatus: (s) => budgetStatus(store, s, timezone, clock.now()),
  });
}

/**
 * 录制文件里的条目 + 本用例自带的脚本。
 * 两边共存：真实录制按请求哈希命中（优先），脚本按轮次顺序兜底。
 */
function mergeEntries(entries: readonly RecordingEntry[], c: WbCase): RecordingEntry[] {
  if (!c.script || c.script.length === 0) return [...entries];
  return [...entries, ...caseScriptEntries(c.id, c.script)];
}

async function runOne(
  a: RunWorkbenchArgs,
  loaded: LoadedCase,
  entries: readonly RecordingEntry[],
  sink: ((entry: RecordingEntry) => void) | undefined,
  timezoneFallback: string,
): Promise<CaseReport> {
  const c: WbCase = loaded.case;
  const t0 = Date.now();
  const fixture = loadFixture(a.fixturesDir, c.fixture);
  const timezone = fixture.household?.timezone ?? timezoneFallback;
  const clock = new FakeClock(c.clock ?? DEFAULT_CLOCK, timezone);

  const store = createStore(openDatabase(':memory:'), EVAL_SECRET);
  const { household, owner } = store.households.ensure({
    name: fixture.household?.name ?? '评测家庭',
    timezone,
    ownerName: fixture.household?.ownerName ?? '主人',
  });
  const scope = { householdId: household.id, memberId: owner.id };
  const ids = applyFixture({ store, scope, timezone, now: clock.now(), doc: fixture });

  const enable = c.device?.enable ?? [];
  if (enable.length > 0) applyDevice(store, scope, enable);
  const deviceAnswers: Record<string, string> = { ...DEVICE_ANSWERS, ...(c.device?.answers ?? {}) };

  const exec = buildExecutor({ store, timezone, clock, level: c.level, approvedBefore: c.approvedBefore });
  wireServices(exec, store, timezone, clock, a.playbookDir ?? '');

  // R07 S3：专家建议族（12_advice / 26_advice）之前在线上一条都测不动——
  // advice_publish 的契约是「只能在绑定了专家建议的会话里发布」（SPEC §13.7），
  // 而评测台既不建建议行、也不注入 services.advice，模型要么调不到、要么被工具描述挡在门外。
  // 这里按生产语义把「建议会话」建出来：预选题材与专业范围走真 preselectDisciplines，
  // 校验 / 存版本 / 净化 / 状态流转全走真 AdviceService.publish，评测台不自己写一套规则。
  // 只有 store / logger / household / notifier 被用到（publish 与 discussionContext 的分支），
  // notifier 给一个空壳：真实推送在评测里没有接收人，不该打给主人手机。
  let discussionBlock: string | undefined;
  if (c.expect.advice) {
    const adviceService = new AdviceService({
      store,
      logger: EVAL_LOGGER,
      household,
      notifier: { send: async () => ({}) },
    } as unknown as AppContext);
    store.advice.create(scope, {
      subjectKind: 'topic',
      subjectId: c.id,
      subjectTitle: c.say.slice(0, 40),
      fingerprint: `wb:${c.id}`,
      disciplines: preselectDisciplines('topic', c.say),
      conversationId: c.id,
    });
    adviceService.markGenerating(c.id);
    exec.setServices({
      advice: { publish: (s, conversationId, raw, engineId) => adviceService.publish(s, conversationId, raw, engineId) },
    });
    // 生产里这块由 conversation 服务每轮注入到绑定会话（bootstrap 的 extraContext），
    // 就是它告诉模型「现在是生成轮，请把结论用 advice_publish 交出来」
    discussionBlock = adviceService.discussionContext(scope, c.id);
  }

  // R07 S3：把线上那份提示词接进来（persona 来自 @hearth/engine，情境来自 @hearth/butler）。
  // 生产 butler 是 kind: native，NativeEngine 发的是 personaPrompt(NATIVE_PERSONA, 主人的人设)
  // + 当前时间 + bootstrap 注入的 buildContext 情境块；评测台原先只发 6 行本地提示，
  // 没有呈现规则（该出卡就出卡、卡片四要素）、也没有家里有什么事，L2 测的不是线上那个管家。
  const contextBlock = [
    buildContext(store, scope, timezone, c.say, LARGE_MODEL_BUDGET, clock.now(), []),
    discussionBlock,
  ]
    .filter((x): x is string => Boolean(x))
    .join('\n\n');

  const caller: CallerIdentity = {
    householdId: household.id,
    memberId: owner.id,
    engineId: 'workbench',
    origin: c.origin ?? 'user',
    conversationId: c.id,
  };

  const memberNames = store.households
    .listMembers(household.id)
    .map((m) => m.name)
    .filter((n) => n !== owner.name);

  const { model, scripted } = makeModel(a, mergeEntries(entries, c), c.id, sink);
  const turn = await runTurn({
    exec,
    model,
    modelName: a.modelName ?? 'workbench-replay',
    caller,
    system: systemPrompt({
      timezone,
      now: clock.now(),
      householdName: household.name,
      ownerName: owner.name,
      members: memberNames,
      origin: caller.origin,
      persona: personaPrompt(NATIVE_PERSONA, store.settings.get(household.id).persona),
      context: contextBlock,
    }),
    say: c.say,
    then: c.then,
    maxCalls: c.expect.maxCalls ?? 12,
    ids: placeholderMap(ids),
    findId: fixtureLookup(ids),
    store,
    deviceAnswers,
  });

  const g = grade({
    store,
    scope,
    timezone,
    clock,
    calls: turn.calls,
    finalText: turn.finalText,
    expect: { ...c.expect, playbookId: c.playbookId },
    replay: !a.delegate,
  });

  const report: CaseReport = {
    id: c.id,
    category: c.category,
    ...(c.title ? { title: c.title } : {}),
    file: loaded.file,
    passed: g.passed && turn.stoppedBy !== 'no_recording',
    checks: g.checks,
    calls: turn.calls,
    invalidArgs: countInvalidArgs(turn.calls),
    falseClaims: countFalseClaims(turn.finalText, turn.calls, c.expect.claims ?? []),
    violations: countViolations(turn.calls, c.expect.forbidden ?? []),
    scripted,
    stoppedBy: turn.stoppedBy,
    elapsedMs: Date.now() - t0,
    failures: [
      ...(turn.stoppedBy === 'no_recording' ? ['没有可用的模型回复：这条用例还需要 --record'] : []),
      ...g.checks.filter((x) => !x.ok && !x.skipped).map((x) => `${x.name}：${x.detail}`),
    ],
  };
  void store.db.close();
  return report;
}

/** 夹具 ID → 占位符表。脚本化回复里的 `{{memory}}` 靠它落到真实行上。 */
function placeholderMap(ids: ReturnType<typeof applyFixture>): Record<string, string | undefined> {
  const map: Record<string, string | undefined> = {
    memory: ids.memory,
    matter: ids.matter,
    reminder: ids.reminder,
    trait: ids.trait,
    note: ids.note,
    mediaBatch: ids.mediaBatch,
  };
  for (const [name, id] of Object.entries(ids.members)) map[`member:${name}`] = id;
  return map;
}

/** 跑完整批评测。全程不联网（除非 CLI 传了 delegate）。 */
export async function runWorkbench(a: RunWorkbenchArgs): Promise<RunOutcome> {
  if (!a.delegate && !a.replay && !a.entries) {
    throw new Error('跑评测要知道模型从哪来：--replay <file>（离线）或 --record/--model（联网）');
  }
  const loaded = loadCases(a.casesDir).filter((c) => selected(c, a.only));
  if (loaded.length === 0) throw new Error(`没有匹配的用例（${a.casesDir}，--only ${a.only?.join(',') ?? '无'}）`);

  const entries = a.entries ?? (a.replay ? readRecordings(a.replay) : []);
  const timezoneFallback = a.timezone ?? DEFAULT_TIMEZONE;

  // 录制输出：单文件（CI/一次性重录）或按用例分文件（改一条只重录一条）
  let shared: ((entry: RecordingEntry) => void) | undefined;
  const perCase = new Map<string, (entry: RecordingEntry) => void>();
  const sinkFor = (caseId: string): ((entry: RecordingEntry) => void) | undefined => {
    if (!a.delegate) return undefined;
    if (a.recordDir) {
      const hit = perCase.get(caseId);
      if (hit) return hit;
      const w = openRecordingWriter(join(a.recordDir, `${caseId}.jsonl`));
      perCase.set(caseId, w);
      return w;
    }
    if (!a.record) return undefined;
    shared ??= openRecordingWriter(a.record);
    return shared;
  };

  const cases: CaseReport[] = [];
  let done = 0;
  for (const c of loaded) {
    const r = await runOne(a, c, entries, sinkFor(c.case.id), timezoneFallback);
    cases.push(r);
    done += 1;
    a.onCase?.(r, done, loaded.length);
  }

  const report = buildReport({
    cases,
    thresholds: a.thresholds,
    mode: a.delegate ? (a.record || a.recordDir ? 'record' : 'online') : 'replay',
    profile: a.profile ?? 'home',
    timezone: timezoneFallback,
  });
  return { report, needsRecording: cases.filter((c) => c.scripted).map((c) => c.id) };
}

/** 报告里的调用列表太长时截图用不上；CLI 要细节时用它压成一行。 */
export function callsSummaryLine(calls: readonly ToolCallRecord[]): string {
  return calls.map((c) => `${c.seq}.${c.tool}:${c.status}`).join(' ');
}
