import type {
  AdviceInput,
  AdviceVersion,
  CardActionDo,
  DisciplineId,
  Logger,
  SubjectKind,
  SubjectRef,
} from '@hearth/core';
import {
  CARD_TOOL_WHITELIST,
  DISCIPLINES,
  REGULATED_DISCLAIMER,
  SUBJECT_LABELS,
  adviceInputSchema,
  isSpecific,
  isVague,
  sanitizeText,
} from '@hearth/core';
import type { Scope, StoredAdvice } from '@hearth/store';
import type { z } from 'zod';
import type { AppContext } from '../context.js';
import { preselectDisciplines } from './disciplines.js';
import { isStale, resolveSubject } from './subject.js';

/**
 * 专家建议服务（R06 M7，SPEC §13.6）。一份建议 = 一个对象 + 一个绑定会话 + 多个版本。
 * open 建/重生成（后台任务在绑定会话里跑）；publish 是引擎提交入口（校验→净化→补全→存版本）；
 * discussionContext 每轮注入到绑定会话，让引擎紧扣这件事；view 给建议页读取。
 */

/** 生成任务结束钩子（bootstrap 用来把会话移出 generatingConversations；见 §13.6 步骤 5）。 */
export type OpenResult = {
  adviceId: string;
  conversationId: string;
  status: 'generating' | 'ready' | 'failed';
  version: number;
  stale: boolean;
  taskId?: string;
};

export type AdviceView = {
  id: string;
  subject: { kind: SubjectKind; id: string; title: string };
  status: 'generating' | 'ready' | 'failed';
  version: number;
  stale: boolean;
  versions: Array<{ version: number; createdAt: string; changeNote: string | null }>;
  current?: AdviceVersion;
  conversationId: string;
  error?: string;
};

const DMAP = new Map(DISCIPLINES.map((d) => [d.id, d] as const));
const meta = (id: DisciplineId): { id: DisciplineId; label: string; regulated: boolean } => {
  const d = DMAP.get(id);
  return d ? { id: d.id, label: d.label, regulated: d.regulated } : { id, label: id, regulated: false };
};

const WHO_CN: Record<'me' | 'butler' | 'family', string> = { me: '主人', butler: '管家', family: '家人' };

/** 把 zod 问题压成一句给模型看的中文（与卡片同一风格，让它改了再提交）。 */
function adviceIssuesToText(err: z.ZodError): string {
  const parts = err.issues.slice(0, 3).map((i) => {
    const path = i.path.join('.') || '字段';
    if (i.code === 'too_big') return `${path} 超出上限（最多 ${String(i.maximum)} ${i.type === 'array' ? '项' : '字'}）`;
    if (i.code === 'too_small') return `${path} 太少（至少 ${String(i.minimum ?? 1)} ${i.type === 'array' ? '项' : '字'}）`;
    if (i.code === 'invalid_type') return `${path} 缺失或类型不对`;
    if (i.code === 'unrecognized_keys') return `不认识的字段：${(i.keys ?? []).join('、')}（建议字段以 schema 为准）`;
    if (i.code === 'invalid_enum_value') return `${path} 只能取 ${(i.options ?? []).join(' | ')}`;
    if (i.code === 'invalid_string') return `${path} 格式不对`;
    return `${path}：${i.message}`;
  });
  return parts.join('；');
}

/** 只净化给主人看的文字；结构、args、日期一律不动。 */
function sanitizeAdvice(a: AdviceInput): AdviceInput {
  const t = (s: string): string => sanitizeText(s);
  return {
    ...a,
    summary: t(a.summary),
    because: a.because.map(t),
    perspectives: a.perspectives.map((p) => ({
      ...p,
      headline: t(p.headline),
      points: p.points.map(t),
      ...(p.risk !== undefined ? { risk: t(p.risk) } : {}),
    })),
    tradeoffs: a.tradeoffs.map((x) => ({ ...x, text: t(x.text) })),
    plan: a.plan.map((st) => ({ ...st, step: t(st.step) })),
    questions: a.questions.map(t),
    replaced: a.replaced.map((r) => ({ ...r, why: t(r.why) })),
    evidence: a.evidence.map((e) => ({ ...e, label: t(e.label) })),
    ...(a.changeNote !== undefined ? { changeNote: t(a.changeNote) } : {}),
  };
}

/** plan[].do 若是 tool/batch，工具名必须在按钮白名单内（schema 已保证，这里再查一次防旧数据）。 */
function offendingTool(doIt: CardActionDo | undefined): string | undefined {
  if (!doIt) return undefined;
  const bad = (name: string): boolean =>
    !(CARD_TOOL_WHITELIST as readonly string[]).includes(name);
  if (doIt.kind === 'tool') return bad(doIt.name) ? doIt.name : undefined;
  if (doIt.kind === 'batch') {
    for (const it of doIt.items) if (bad(it.name)) return it.name;
  }
  return undefined;
}

export class AdviceService {
  /** 正在生成第 1 版的会话；用于区分"生成轮"（允许发布）与"主人提问轮"（不许发布）。 */
  private readonly generatingConversations = new Set<string>();

  constructor(private readonly ctx: AppContext) {
    this.restoreGenerating();
  }

  private now(): Date {
    return new Date();
  }

  private log(): Logger {
    return this.ctx.logger;
  }

  /** 进程重启后：把仍在生成（任务还活着）的会话放回集合（SPEC §13.6 末）。 */
  private restoreGenerating(): void {
    for (const a of this.ctx.store.advice.listGenerating(this.ctx.household.id)) {
      const s: Scope = { householdId: a.householdId, memberId: a.memberId };
      if (this.isTaskAlive(s, a.taskId)) this.generatingConversations.add(a.conversationId);
    }
  }

  private isTaskAlive(scope: Scope, taskId: string | null): boolean {
    if (!taskId) return false;
    const t = this.ctx.store.tasks.get(scope, taskId);
    return t !== undefined && (t.status === 'queued' || t.status === 'running');
  }

  /** 生成任务结束（由 TaskRunner 的 onFinished 钩子调用）：移出集合；若仍是 generating → 判失败。 */
  onTaskFinished(scope: Scope, conversationId: string, ok: boolean): void {
    this.generatingConversations.delete(conversationId);
    void ok; // 任务成功但没调 publish（引擎只回了一句）同样视为没生成出来
    const advice = this.ctx.store.advice.byConversation(scope, conversationId);
    if (!advice || advice.status !== 'generating') return;
    this.ctx.store.advice.setStatus(scope, advice.id, 'failed', '没有生成出建议');
  }

  markGenerating(conversationId: string): void {
    this.generatingConversations.add(conversationId);
  }

  /** 打开建议页：已有 ready 且不过期 → 返回；generating 且任务活着 → 返回；否则建 / 重生成。 */
  open(
    scope: Scope,
    ref: SubjectRef,
    o: { refresh?: boolean },
  ): ({ ok: true } & OpenResult) | { ok: false; error: string } {
    const store = this.ctx.store;
    const resolved = resolveSubject(this.ctx, scope, ref);
    if (!resolved) return { ok: false, error: 'subject_not_found' };

    const now = this.now();
    const existing = store.advice.bySubject(scope, resolved.kind, resolved.id);
    if (existing) {
      const stale = isStale(existing, resolved, now);
      if (existing.status === 'ready' && !stale && !o.refresh) {
        return {
          ok: true,
          adviceId: existing.id,
          conversationId: existing.conversationId,
          status: 'ready',
          version: existing.currentVersion,
          stale: false,
        };
      }
      if (existing.status === 'generating' && this.isTaskAlive(scope, existing.taskId)) {
        return {
          ok: true,
          adviceId: existing.id,
          conversationId: existing.conversationId,
          status: 'generating',
          version: existing.currentVersion,
          stale,
          taskId: existing.taskId ?? undefined,
        };
      }
    }

    const disciplines = preselectDisciplines(resolved.kind, resolved.text);
    const engineId = this.ctx.taskEngine();
    let advice: StoredAdvice | undefined;
    if (!existing) {
      const conv = store.conversations.create(
        scope,
        engineId,
        `建议：${resolved.title.slice(0, 30)}`,
      );
      advice = store.advice.create(scope, {
        subjectKind: resolved.kind,
        subjectId: resolved.id,
        subjectTitle: resolved.title,
        fingerprint: resolved.fingerprint,
        disciplines,
        conversationId: conv.id,
      });
    } else {
      store.advice.refresh(scope, existing.id, resolved.fingerprint, resolved.title, disciplines);
      advice = store.advice.get(scope, existing.id);
    }
    if (!advice) return { ok: false, error: 'subject_not_found' };

    const nextVersion = advice.currentVersion + 1;
    const prompt = this.generationPrompt(resolved.title, resolved.kind, resolved.text, disciplines, nextVersion);
    const task = store.tasks.create(scope, {
      engineId,
      conversationId: advice.conversationId,
      kind: 'advice',
      title: `专家建议：${resolved.title.slice(0, 30)}`,
      prompt,
    });
    store.advice.setTask(scope, advice.id, task.id);
    this.generatingConversations.add(advice.conversationId);
    store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'advice.generate',
      decision: 'ok',
      target: task.id,
      detail: { adviceId: advice.id, subject: `${resolved.kind}:${resolved.id}`, version: nextVersion },
    });
    this.ctx.tasks.pump();
    return {
      ok: true,
      adviceId: advice.id,
      conversationId: advice.conversationId,
      status: 'generating',
      version: advice.currentVersion,
      stale: existing ? isStale(existing, resolved, now) : false,
      taskId: task.id,
    };
  }

  /** 生成提示词（SPEC §13.6，照抄模板，变量用真实值）。 */
  generationPrompt(
    title: string,
    kind: SubjectKind,
    text: string,
    disciplines: DisciplineId[],
    n: number,
  ): string {
    const lines = disciplines.map((id) => `- ${meta(id).label}（${id}）`);
    const extra = text
      .split('\n')
      .map((l) => l.trim())
      .filter((l) => l !== '' && l !== title);
    return [
      `（专家建议 · 第 ${String(n)} 版${n > 1 ? '（重新生成）' : ''}）`,
      '主人想听听关于这件事的专业建议：',
      `【${SUBJECT_LABELS[kind]}】${title}`,
      ...extra,
      '',
      `请从这几个专业视角分析（Hearth 已按内容预选；你可以最多替换 2 个，写进 replaced 并说明理由）：`,
      ...lines,
      '',
      '做法：',
      '1. 先用 memory_search 查和这件事相关的记忆（预算、家人、健康、偏好、过往经历），用 user_model_read 看主人的偏好与决策风格；需要账目用 finance_query，需要日程用 calendar_query。',
      '2. 需要外部事实（价格、政策、规定、指南、时刻表）用 web_search / web_fetch，并把来源写进 evidence；查不到就不要写这条事实。',
      '3. 每个专业给 2–4 条建议，每条必须具体：带数字、日期、阈值、具名方法或具体渠道之一。不写"注意安全""合理安排"这类空话。',
      '4. 写出专业之间的冲突与取舍（至少 1 条），给一句话综合结论，"因为你……"写清这份建议是怎么结合主人情况的。',
      '5. 行动计划不超过 6 步，写明谁做（me=主人，butler=管家，family=家人）；能直接办的步骤带上 do（只能用 reminder_create、reminder_update、matter_create、matter_step、plan_create、routine_create、memory_save、budget_set）。',
      '6. 医疗、法律、税务、投资只给通用信息和"该找谁、去哪办"，不下诊断、不给具体用药剂量、不推荐具体投资产品。',
      '7. 最后调用 advice_publish 提交。如果返回错误，按错误原因改了再提交，最多重试 2 次。提交成功后只回复一句"建议已经整理好了"。',
    ].join('\n');
  }

  /** advice_publish 工具落地：按会话找 advice → 校验 → 净化 → 存新版本。 */
  publish(
    scope: Scope,
    conversationId: string,
    raw: unknown,
    engineId: string | null,
  ): { ok: true; version: number } | { ok: false; error: string } {
    const store = this.ctx.store;
    const advice = store.advice.byConversation(scope, conversationId);
    if (!advice) return { ok: false, error: '这个会话不是专家建议会话，不能发布建议' };

    const parsed = adviceInputSchema.safeParse(raw);
    if (!parsed.success) return { ok: false, error: adviceIssuesToText(parsed.error) };
    const input = parsed.data;

    const allow = new Set<DisciplineId>([...advice.disciplines, ...input.replaced.map((r) => r.to)]);
    for (const p of input.perspectives) {
      if (!allow.has(p.discipline)) {
        return { ok: false, error: `视角专业「${p.discipline}」不在预选或替换范围内` };
      }
    }
    for (const r of input.replaced) {
      if (!advice.disciplines.includes(r.from)) {
        return { ok: false, error: `替换的 from「${r.from}」不在预选专业里` };
      }
    }
    const discIds = input.perspectives.map((p) => p.discipline);
    if (new Set(discIds).size !== discIds.length) {
      return { ok: false, error: '视角专业不能重复' };
    }
    const dset = new Set(discIds);
    for (const x of input.tradeoffs) {
      if (x.between[0] === x.between[1]) return { ok: false, error: '取舍的两个专业不能相同' };
      if (!dset.has(x.between[0]) || !dset.has(x.between[1])) {
        return { ok: false, error: '取舍引用的专业必须出现在视角里' };
      }
    }
    for (const [pi, p] of input.perspectives.entries()) {
      for (const [ki, pt] of p.points.entries()) {
        if (isVague(pt)) {
          return { ok: false, error: `第 ${String(pi + 1)} 个视角第 ${String(ki + 1)} 条太空泛：${pt}，请改成具体做法` };
        }
      }
    }
    const allPoints = input.perspectives.flatMap((p) => p.points);
    const specificRatio = allPoints.filter(isSpecific).length / allPoints.length;
    if (specificRatio < 0.7) {
      return {
        ok: false,
        error: `具体建议占比 ${String(Math.round(specificRatio * 100))}%，低于 70%：每条请带数字、日期、阈值、具名方法或具体渠道之一`,
      };
    }
    for (const [i, st] of input.plan.entries()) {
      const bad = offendingTool(st.do);
      if (bad !== undefined) {
        return { ok: false, error: `第 ${String(i + 1)} 步的动作「${bad}」不允许做成一键执行` };
      }
    }
    if (advice.currentVersion >= 1 && input.changeNote === undefined) {
      return { ok: false, error: '这是第 2 版及以后的更新，请在 changeNote 里说明相对上一版改了什么' };
    }

    const clean = sanitizeAdvice(input);
    const disciplines = clean.perspectives.map((p) => meta(p.discipline));
    const regulated = disciplines.some((d) => d.regulated);
    const newVersion = advice.currentVersion + 1;
    const payload: AdviceVersion = {
      ...clean,
      version: newVersion,
      disciplines,
      createdAt: this.now().toISOString(),
      sourceEngine: engineId,
      ...(regulated ? { disclaimer: REGULATED_DISCLAIMER } : {}),
    };
    const stored = store.advice.addVersion(scope, advice.id, payload, engineId);
    store.journal.add(scope, {
      kind: 'advice.published',
      actor: engineId ? `engine:${engineId}` : undefined,
      summary: `整理了专家建议：${advice.subjectTitle}（第 ${String(stored)} 版）`,
      at: this.now(),
    });
    this.log().info({ advice: advice.id, version: stored }, '专家建议已发布新版本');

    if (stored === 1 && this.generatingConversations.has(conversationId)) {
      void this.ctx.notifier
        .send(scope.memberId, {
          title: `「${advice.subjectTitle}」的专家建议好了`,
          body: clean.summary,
          priority: 3,
          tags: ['lightbulb'],
        })
        .catch(() => false);
    }
    return { ok: true, version: stored };
  }

  /** 绑定会话每轮注入的上下文块；不是绑定会话返回 undefined。 */
  discussionContext(scope: Scope, conversationId: string): string | undefined {
    const store = this.ctx.store;
    const advice = store.advice.byConversation(scope, conversationId);
    if (!advice) return undefined;

    if (advice.status === 'generating') {
      if (this.generatingConversations.has(conversationId)) {
        return '[hearth:private]\n<正在讨论>\n这是「专家建议」的生成轮。请按任务说明完成跨学科分析，最后调用 advice_publish 提交完整建议。\n</正在讨论>';
      }
      return '[hearth:private]\n<正在讨论>\n这件事的专家建议还在生成中。先回答主人的问题；不要调用 advice_publish。\n</正在讨论>';
    }

    const cur =
      advice.currentVersion > 0
        ? store.advice.version(scope, advice.id, advice.currentVersion)
        : undefined;
    if (!cur) return undefined;
    const resolved = resolveSubject(this.ctx, scope, this.refFor(advice));
    const stale = resolved ? isStale(advice, resolved, this.now()) : false;
    const p = cur.payload;

    const head = `主人正在和你讨论这件事：【${SUBJECT_LABELS[advice.subjectKind]}】${advice.subjectTitle}${stale ? '（注意：这件事在上次建议之后有变化）' : ''}`;
    const perspectives = p.perspectives.map((x) => `- ${meta(x.discipline).label}：${x.headline}`);
    const plan = p.plan.map((st, i) => `${String(i + 1)}. ${st.step}（${WHO_CN[st.who]}${st.due ? ' · ' + st.due : ''}）`);
    const questions = p.questions.length ? p.questions.join('；') : '无';
    return [
      '[hearth:private]',
      '<正在讨论>',
      head,
      `当前是第 ${String(p.version)} 版建议。综合结论：${p.summary}`,
      '各专业要点：',
      ...perspectives,
      '行动计划：',
      ...plan,
      `待主人回答的问题：${questions}`,
      '规则：回答主人的追问时紧扣这件事和这份建议。主人补充了新情况、否定了某条建议、或要求换个方案时，',
      '重新整理后调用 advice_publish 发布新版本（提交完整内容，不是只提交改动；changeNote 写清改了什么），然后用一两句话告诉主人改了什么。',
      '只是解释、闲聊、小问题时不要发新版本。',
      '</正在讨论>',
    ].join('\n');
  }

  /** 建议页读取。version 省略时取最新一版。 */
  view(scope: Scope, id: string, version?: number): AdviceView | undefined {
    const store = this.ctx.store;
    const advice = store.advice.get(scope, id);
    if (!advice) return undefined;
    const wantVersion = version ?? advice.currentVersion;
    const cur = wantVersion > 0 ? store.advice.version(scope, id, wantVersion) : undefined;
    const resolved = resolveSubject(this.ctx, scope, this.refFor(advice));
    const stale = advice.status === 'ready' && resolved ? isStale(advice, resolved, this.now()) : false;
    return {
      id: advice.id,
      subject: { kind: advice.subjectKind, id: advice.subjectId, title: advice.subjectTitle },
      status: advice.status,
      version: advice.currentVersion,
      stale,
      versions: store.advice.versions(scope, id),
      ...(cur ? { current: cur.payload } : {}),
      conversationId: advice.conversationId,
      ...(advice.error !== null ? { error: advice.error } : {}),
    };
  }

  /** 徽标批量查。 */
  summaries(scope: Scope, refs: Array<{ kind: SubjectKind; id: string }>): StoredAdvice[] {
    return this.ctx.store.advice.summaries(scope, refs);
  }

  /** 列表页徽标：命中已有建议的 (kind,id) 各回一条，含是否过期（ready 且指纹变了或超 7 天）。 */
  badges(
    scope: Scope,
    refs: Array<{ kind: SubjectKind; id: string }>,
  ): Array<{ kind: SubjectKind; id: string; adviceId: string; status: 'generating' | 'ready' | 'failed'; version: number; stale: boolean }> {
    const now = this.now();
    return this.ctx.store.advice.summaries(scope, refs).map((a) => {
      const resolved = a.status === 'ready' ? resolveSubject(this.ctx, scope, this.refFor(a)) : undefined;
      return {
        kind: a.subjectKind,
        id: a.subjectId,
        adviceId: a.id,
        status: a.status,
        version: a.currentVersion,
        stale: resolved ? isStale(a, resolved, now) : false,
      };
    });
  }

  /** 从 advice 反推 SubjectRef（topic 用标题、其他用库内 id）。 */
  private refFor(advice: StoredAdvice): SubjectRef {
    return advice.subjectKind === 'topic'
      ? { kind: 'topic', title: advice.subjectTitle }
      : { kind: advice.subjectKind, id: advice.subjectId };
  }
}
