import type { Logger } from '@hearth/core';
import { errorMessage } from '@hearth/core';
import type { AgentEngine } from './types.js';
import {
  FALLBACK_WINDOW_MS,
  errorSummary,
  isTripped,
  nextBackoff,
  shouldTrip,
  tripUntil,
} from './supervisor-logic.js';

/*
 * 引擎监督（docs/R05_PLAN.md W6.2，任务 2.1–2.3）。
 *
 * 目标很简单：外部引擎（DeepSeek Harness、Hermes）连续出问题时，别再让主人的对话
 * 一遍遍撞墙，先改用内置管家；过几分钟再放一次试探回去。判断全在 supervisor-logic.ts，
 * 这里只做副作用：读写 engine_health 表、切引擎、记日志、通知上层（写管家日志）。
 */

/** engine_health 的读视图（`Store.engineHealth` 结构上就满足，无需适配代码）。 */
export interface EngineHealthView {
  failures: number;
  fallbackUntil: string | null;
  lastError?: string | null;
}

export interface EngineHealthWrite {
  engineId: string;
  failures: number;
  fallbackUntil: string | null;
  lastError: string | null;
}

/** 监督器需要的存储能力：一条引擎的健康记录。 */
export interface HealthStore {
  get(id: string): EngineHealthView | undefined;
  save(row: EngineHealthWrite): void;
}

/** 监督器需要的注册表能力（`EngineRegistry` 结构上就满足）。 */
export interface SupervisorRegistry {
  get(id: string): AgentEngine;
  has(id: string): boolean;
  list(): AgentEngine[];
}

export interface EngineSupervisorOptions {
  registry: SupervisorRegistry;
  health: HealthStore;
  /** 熔断期间顶上的引擎；通常就是配置的 `engines.fallback`。不配则熔断不生效（只记日志） */
  fallbackId?: string;
  logger: Logger;
  /** 进入熔断时回调：bootstrap 用它写一条主人看得懂的管家日志 */
  onTrip?: (engineId: string, until: Date) => void;
  now?: () => Date;
  /** 健康循环的节拍（默认 60_000）；`startHealthLoop` 传入的值优先级更高 */
  healthIntervalMs?: number;
  /** 覆盖触发阈值（默认 TRIP_AFTER = 3） */
  tripAfter?: number;
  /** 覆盖熔断时长（默认 5 分钟） */
  fallbackWindowMs?: number;
}

export interface EngineSupervisorStatus {
  engineId: string;
  failures: number;
  tripped: boolean;
  fallbackUntil: string | null;
  /** 熔断期实际会用的引擎；没有可用备用引擎时为 null */
  fallbackEngineId: string | null;
}

export class EngineSupervisor {
  private timer: NodeJS.Timeout | undefined;
  /**
   * 已经 stop() 的标记。关定时器不等于没有副作用：回调可能已经在途，而调用方紧接着
   * 就把数据库关了（`hearthd doctor` 就是这样崩的——探测还在 await 里，回来时连接已关闭）。
   * 所以 stop() 之后 checkHealth 一律不再读写存储，在途的那一轮也直接放弃。
   */
  private stopped = false;
  private intervalMs: number;
  /** 每台引擎上次做健康检查的时间，用来按失败次数退避 */
  private readonly lastProbe = new Map<string, number>();
  private readonly now: () => Date;
  private readonly windowMs: number;

  constructor(private readonly options: EngineSupervisorOptions) {
    this.now = options.now ?? (() => new Date());
    this.intervalMs = options.healthIntervalMs ?? 60_000;
    this.windowMs = options.fallbackWindowMs ?? FALLBACK_WINDOW_MS;
  }

  /**
   * 这一轮该用哪台引擎。熔断期内且有可用备用引擎时返回备用的，否则照原样。
   * 不修改会话绑定的引擎：熔断只是临时绕行，引擎恢复后老会话自动回到老引擎继续（W6.3 的续接才靠得住）。
   */
  pick(engineId: string): AgentEngine {
    const row = this.options.health.get(engineId);
    if (!isTripped(row?.fallbackUntil, this.now())) return this.options.registry.get(engineId);
    const fallback = this.fallbackFor(engineId);
    if (!fallback) return this.options.registry.get(engineId);
    this.options.logger.warn(
      { engine: engineId, fallback, until: row?.fallbackUntil },
      '引擎处于熔断期，本轮使用备用引擎',
    );
    return this.options.registry.get(fallback);
  }

  /**
   * 记一笔结果。`ok` 会把连续失败清零并解除熔断；`fail` 累计到阈值进入熔断。
   * 熔断期内的再次失败不推迟到期时间：到期后放开一次半开试探，再失败立刻重新熔断。
   */
  report(engineId: string, outcome: 'ok' | 'fail', err?: string): void {
    const now = this.now();
    const row = this.options.health.get(engineId);
    const failures = row?.failures ?? 0;
    const fallbackUntil = row?.fallbackUntil ?? null;
    const lastError = row?.lastError ?? null;

    if (outcome === 'ok') {
      if (failures === 0 && !fallbackUntil && !lastError) return; // 干净的记录不写库
      this.options.health.save({ engineId, failures: 0, fallbackUntil: null, lastError: null });
      if (isTripped(fallbackUntil, now)) {
        this.options.logger.info({ engine: engineId }, '引擎本轮正常，提前解除熔断');
      }
      return;
    }

    const next = failures + 1;
    const trip = shouldTrip(next, this.options.tripAfter) && !isTripped(fallbackUntil, now);
    const until = trip ? tripUntil(now, this.windowMs) : null;
    this.options.health.save({
      engineId,
      failures: next,
      fallbackUntil: trip ? (until?.toISOString() ?? null) : fallbackUntil,
      lastError: errorSummary(err) ?? lastError,
    });
    if (!trip) return;

    const fallback = this.fallbackFor(engineId);
    this.options.logger.error(
      { engine: engineId, failures: next, until: until?.toISOString(), fallback: fallback ?? null },
      '引擎连续失败，临时改用备用引擎',
    );
    try {
      this.options.onTrip?.(engineId, until ?? now);
    } catch (err2) {
      this.options.logger.warn({ err: errorMessage(err2) }, '写熔断通知失败');
    }
  }

  /** 当前状态（诊断页 / `hearthd doctor` 用）。 */
  status(engineId: string): EngineSupervisorStatus {
    const row = this.options.health.get(engineId);
    return {
      engineId,
      failures: row?.failures ?? 0,
      tripped: isTripped(row?.fallbackUntil, this.now()),
      fallbackUntil: row?.fallbackUntil ?? null,
      fallbackEngineId: this.fallbackFor(engineId),
    };
  }

  /**
   * 每 intervalMs 检查一次各引擎健康。
   * 检查通过时提前解除熔断（不必干等满 5 分钟）；检查不通过**不**计入连续失败——
   * 探测抖动不该把引擎锁死，真正该计数的是主人那一轮对话的失败。
   */
  startHealthLoop(intervalMs = this.intervalMs): void {
    if (this.timer) return;
    this.stopped = false; // 重新启动，撤销上次的停止标记
    this.intervalMs = intervalMs;
    this.timer = setInterval(() => void this.checkHealth(), intervalMs);
    this.timer.unref?.();
  }

  /** 停掉健康循环，并让之后（包括已经在途）的检查不再碰存储。 */
  stop(): void {
    if (this.timer) clearInterval(this.timer);
    this.timer = undefined;
    this.stopped = true;
  }

  /**
   * 走一遍健康检查（健康循环调它，`hearthd doctor` 与测试也可以直接调）。
   * 按失败次数退避：失败的引擎查得勤反而添乱，所以最少隔 nextBackoff 才查一次。
   * 检查不通过不计入连续失败：探测抖动不该把引擎锁死，真正该计数的是主人那一轮对话。
   * stop() 之后什么都不是：调用方可能已经把存储关了。
   */
  async checkHealth(): Promise<void> {
    if (this.stopped) return;
    const nowMs = this.now().getTime();
    for (const engine of this.options.registry.list()) {
      const row = this.options.health.get(engine.id);
      const failures = row?.failures ?? 0;
      if (!this.dueFor(engine.id, failures, nowMs)) continue;
      this.lastProbe.set(engine.id, nowMs);
      let result: { ok: boolean; detail?: string };
      try {
        result = await engine.health();
      } catch (err) {
        result = { ok: false, detail: errorMessage(err) };
      }
      if (this.stopped) return; // 探测在途的时候调用方可能已收尾（数据库已关）
      if (result.ok) {
        if (failures > 0 || row?.fallbackUntil) {
          this.options.health.save({
            engineId: engine.id,
            failures: 0,
            fallbackUntil: null,
            lastError: null,
          });
          this.options.logger.info(
            { engine: engine.id, detail: result.detail },
            '引擎健康检查恢复，熔断提前结束',
          );
        }
        continue;
      }
      this.options.health.save({
        engineId: engine.id,
        failures,
        fallbackUntil: row?.fallbackUntil ?? null,
        lastError: errorSummary(result.detail),
      });
      this.options.logger.warn(
        { engine: engine.id, detail: result.detail },
        '引擎健康检查未通过（不计入连续失败）',
      );
    }
  }

  /** 备用引擎：配了、存在、且不是它自己。 */
  private fallbackFor(engineId: string): string | null {
    const fb = this.options.fallbackId;
    if (!fb || fb === engineId) return null;
    return this.options.registry.has(fb) ? fb : null;
  }

  /** 失败越多查得越慢：正常按节拍，失败过的至少间隔 nextBackoff。 */
  private dueFor(engineId: string, failures: number, nowMs: number): boolean {
    const last = this.lastProbe.get(engineId) ?? 0;
    const gap = Math.max(this.intervalMs, nextBackoff(failures));
    return nowMs - last >= gap;
  }
}
