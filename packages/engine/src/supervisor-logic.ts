/*
 * 引擎监督的纯判断（docs/R05_PLAN.md W6.1，任务 2.1–2.3）。
 *
 * 这里只有"该不该熔断、什么时候恢复、这次失败算不算数"这类决策，
 * 不碰进程、不碰数据库：所有副作用留在 supervisor.ts 与 gateway 里，
 * 因此这几个函数可以被穷举测试。
 */

/** 连续失败后的退避节拍：第 1 次等 1 秒，第 2 次 5 秒，第 3 次起 30 秒。 */
export const BACKOFF_MS = [1000, 5000, 30000] as const;

/** 连续失败多少次进入熔断。 */
export const TRIP_AFTER = 3;

/** 熔断后先改用备用引擎的时长（5 分钟），到期放开一次试探。 */
export const FALLBACK_WINDOW_MS = 5 * 60_000;

/** last_error 落库前的截断长度：错误里可能带着上游响应体，不能无限存。 */
export const MAX_ERROR_LEN = 500;

/** 第 failures 次失败之后该等多久（毫秒）。没有失败时按第一档返回。 */
export function nextBackoff(failures: number): number {
  const i = Math.max(0, Math.floor(failures) - 1);
  return BACKOFF_MS[Math.min(i, BACKOFF_MS.length - 1)];
}

/** 失败次数是否已经够触发熔断。tripAfter 只给测试与特殊配置留口子，默认用 TRIP_AFTER。 */
export function shouldTrip(failures: number, tripAfter: number = TRIP_AFTER): boolean {
  return Math.floor(failures) >= tripAfter;
}

/**
 * 当前是否处于熔断期。
 * 时间戳无法解析时按"未熔断"处理：宁可多试一次，也不要因为一条脏数据把引擎永久锁死。
 */
export function isTripped(fallbackUntil: string | null | undefined, now: Date): boolean {
  if (!fallbackUntil) return false;
  const until = Date.parse(fallbackUntil);
  if (Number.isNaN(until)) return false;
  return until > now.getTime();
}

/** 熔断到期时间：从现在开始算 windowMs。 */
export function tripUntil(now: Date, windowMs: number = FALLBACK_WINDOW_MS): Date {
  return new Date(now.getTime() + windowMs);
}

/**
 * 一次引擎错误要不要计入连续失败。
 *
 * 只有一类不算：主人（或客户端）主动停止。把"用户按了停止"记成引擎故障，
 * 会出现"主人连着取消三次 → 内置管家被熔断"这种荒谬结果。
 *
 * retryable 不参与判断：可重试的超时连续三次，恰恰说明引擎或它的上游有问题，
 * 正是熔断要保护的场景；不可重试的错误（配置、鉴权）更是如此。
 */
export function classifyFailure(
  ev: { code: string; retryable: boolean },
  aborted: boolean,
): 'count' | 'ignore' {
  if (aborted) return 'ignore';
  const code = (ev?.code ?? '').toLowerCase();
  if (code === 'cancelled' || code === 'aborted' || code === 'client_gone') return 'ignore';
  if (code.endsWith('_cancelled')) return 'ignore';
  return 'count';
}

export type TurnOutcome = 'ok' | 'fail' | 'ignore';

/**
 * 一轮对话结束后给监督器的结论（ConversationService 用它决定是否记账）。
 * 单独抽成纯函数，是为了让"哪些轮次算失败"这件事只有一处定义、可被穷举测试。
 */
export function turnOutcome(
  t: { status: 'complete' | 'error' | 'cancelled'; code?: string; retryable?: boolean },
  aborted: boolean,
): TurnOutcome {
  if (t.status === 'complete') return aborted ? 'ignore' : 'ok';
  if (t.status === 'cancelled') return 'ignore';
  const code = t.code ?? 'engine_error';
  return classifyFailure({ code, retryable: t.retryable ?? true }, aborted) === 'count'
    ? 'fail'
    : 'ignore';
}

/**
 * dsh 的 `session/prompt` 报"会话不存在"时的识别（W6.3 续接）。
 *
 * DSH 进程重启后它自己的会话还在磁盘上（DSH_HOME），所以续接一般成立；
 * 只有会话真的没了才需要清掉映射、带着 Hearth 的历史重来一次。
 * 注意不要匹配 "not initialized"——那是握手顺序问题，重试也没用。
 */
export function isSessionGoneMessage(message: string): boolean {
  const s = (message ?? '').toLowerCase();
  if (!s) return false;
  return (
    /session\s*not\s*found/.test(s) ||
    /unknown\s+session/.test(s) ||
    /no\s+such\s+session/.test(s) ||
    /session\s*does\s*not\s*exist/.test(s) ||
    /invalid\s+session/.test(s) ||
    s.includes('会话不存在')
  );
}

/**
 * 续接不可用、需要「清掉映射 + 带历史重放一次」的信号（D1）。
 *
 * 两类：
 *   1. 会话真的没了（isSessionGoneMessage）；
 *   2. dsh 子进程取消后重启，旧会话仍在磁盘，续接时反而撞 `session "…" already exists`
 *      —— 这时 Hearth 仍持有映射、仍标 resumed，必须同样走重放，否则该会话永久中毒。
 * 要求命中 "already exists" 时同句里带 session/会话 上下文，避免把「文件已存在」之类的错误误判成会话问题。
 */
export function isSessionRebuildMessage(message: string): boolean {
  if (isSessionGoneMessage(message)) return true;
  const s = (message ?? '').toLowerCase();
  if (!s) return false;
  const hasSessionCtx = s.includes('session') || s.includes('会话');
  const isExists = s.includes('already exists') || s.includes('已存在');
  return hasSessionCtx && isExists;
}

/** 错误摘要：截断 + 压掉换行，方便诊断页一行显示。 */
export function errorSummary(err: string | undefined | null, maxLen: number = MAX_ERROR_LEN): string | null {
  if (!err) return null;
  const one = err.replace(/\s+/g, ' ').trim();
  if (!one) return null;
  return one.length > maxLen ? `${one.slice(0, maxLen)}…` : one;
}
