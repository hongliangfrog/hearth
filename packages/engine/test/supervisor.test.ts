import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { EngineSupervisor } from '../src/supervisor.js';
import type { EngineHealthWrite, HealthStore, SupervisorRegistry } from '../src/supervisor.js';
import {
  BACKOFF_MS,
  FALLBACK_WINDOW_MS,
  TRIP_AFTER,
  classifyFailure,
  errorSummary,
  isSessionGoneMessage,
  isSessionRebuildMessage,
  isTripped,
  nextBackoff,
  shouldTrip,
  tripUntil,
  turnOutcome,
} from '../src/supervisor-logic.js';
import type { AgentEngine } from '../src/index.js';

const logger = createLogger({ level: 'silent' });
const T0 = new Date('2026-10-07T09:00:00.000Z');

// ---------------------------------------------------------------------------
// 假件：HealthStore 用内存 Map，注册表用假引擎
// ---------------------------------------------------------------------------

class FakeHealth implements HealthStore {
  readonly rows = new Map<string, EngineHealthWrite>();
  saves = 0;

  get(id: string) {
    const r = this.rows.get(id);
    return r
      ? { failures: r.failures, fallbackUntil: r.fallbackUntil, lastError: r.lastError }
      : undefined;
  }

  save(row: EngineHealthWrite): void {
    this.saves++;
    this.rows.set(row.engineId, { ...row });
  }
}

function fakeEngine(
  id: string,
  health: () => { ok: boolean; detail?: string } = () => ({ ok: true }),
): AgentEngine {
  return {
    id,
    capabilities: () => ({
      streaming: true,
      toolEvents: true,
      cancel: true,
      backgroundTasks: true,
      nativeMemory: false,
      nativeSkills: false,
      multimodalInput: false,
    }),
    health: async () => health(),
    verifyProvisioning: async () => ({ engineId: id, ok: true, checks: [] }),
    // 监督器不发消息，这里只要类型对得上
    send: async function* () {
      yield { type: 'done' as const };
    },
  };
}

function fakeRegistry(engines: AgentEngine[]): SupervisorRegistry {
  const byId = new Map(engines.map((e) => [e.id, e]));
  return {
    get: (id) => {
      const e = byId.get(id);
      if (!e) throw new Error(`没有这台引擎：${id}`);
      return e;
    },
    has: (id) => byId.has(id),
    list: () => [...byId.values()],
  };
}

/** 可拨动的时钟：测试里直接把时间往前推，不用等。 */
function clock(start: Date) {
  const state = { now: start };
  return {
    now: () => state.now,
    advance: (ms: number) => {
      state.now = new Date(state.now.getTime() + ms);
    },
  };
}

// ---------------------------------------------------------------------------
// W6.1 纯函数
// ---------------------------------------------------------------------------

describe('supervisor-logic 纯函数', () => {
  it('退避节拍：1s → 5s → 30s，之后保持 30s', () => {
    expect(BACKOFF_MS).toEqual([1000, 5000, 30000]);
    expect(nextBackoff(0)).toBe(1000);
    expect(nextBackoff(1)).toBe(1000);
    expect(nextBackoff(2)).toBe(5000);
    expect(nextBackoff(3)).toBe(30000);
    expect(nextBackoff(4)).toBe(30000);
    expect(nextBackoff(99)).toBe(30000);
    expect(nextBackoff(-5)).toBe(1000);
  });

  it('触发阈值固定为 3 次', () => {
    expect(TRIP_AFTER).toBe(3);
    expect(shouldTrip(0)).toBe(false);
    expect(shouldTrip(2)).toBe(false);
    expect(shouldTrip(3)).toBe(true);
    expect(shouldTrip(4)).toBe(true);
    expect(shouldTrip(2, 2)).toBe(true);
  });

  it('熔断期内外判定：只看时间戳，脏数据当没熔断', () => {
    expect(isTripped(null, T0)).toBe(false);
    expect(isTripped(undefined, T0)).toBe(false);
    expect(isTripped('', T0)).toBe(false);
    expect(isTripped('不是时间', T0)).toBe(false);
    expect(isTripped(new Date(T0.getTime() + 1).toISOString(), T0)).toBe(true);
    expect(isTripped(new Date(T0.getTime() - 1).toISOString(), T0)).toBe(false);
    // 恰好到点：不再算熔断
    expect(isTripped(T0.toISOString(), T0)).toBe(false);
    expect(tripUntil(T0)).toEqual(new Date(T0.getTime() + FALLBACK_WINDOW_MS));
    expect(FALLBACK_WINDOW_MS).toBe(300_000);
  });

  it('取消不算故障，其余一律计数（含不可重试的错误）', () => {
    expect(classifyFailure({ code: 'engine_timeout', retryable: true }, false)).toBe('count');
    expect(classifyFailure({ code: 'HTTP_402', retryable: false }, false)).toBe('count');
    expect(classifyFailure({ code: 'engine_unavailable', retryable: true }, false)).toBe('count');
    expect(classifyFailure({ code: 'cancelled', retryable: true }, false)).toBe('ignore');
    expect(classifyFailure({ code: 'client_gone', retryable: true }, false)).toBe('ignore');
    expect(classifyFailure({ code: 'task_cancelled', retryable: true }, false)).toBe('ignore');
    // 主人按了停止：无论什么 code 都不该记账
    expect(classifyFailure({ code: 'engine_timeout', retryable: true }, true)).toBe('ignore');
  });

  it('一轮对话的结论：完成 / 失败 / 取消', () => {
    expect(turnOutcome({ status: 'complete' }, false)).toBe('ok');
    expect(turnOutcome({ status: 'complete' }, true)).toBe('ignore');
    expect(turnOutcome({ status: 'cancelled' }, false)).toBe('ignore');
    expect(turnOutcome({ status: 'cancelled' }, true)).toBe('ignore');
    expect(turnOutcome({ status: 'error', code: 'engine_timeout', retryable: true }, false)).toBe(
      'fail',
    );
    expect(
      turnOutcome({ status: 'error', code: 'conversation_failed', retryable: true }, false),
    ).toBe('fail');
    // 没有 code 的错误也按引擎故障算，不能蒙混过关
    expect(turnOutcome({ status: 'error' }, false)).toBe('fail');
    expect(turnOutcome({ status: 'error', code: 'cancelled', retryable: true }, false)).toBe(
      'ignore',
    );
  });

  it('会话丢失的识别：认“没有这个会话”，不认“还没握手”', () => {
    for (const m of [
      'Session not found: cnv_1',
      'unknown session cnv_1',
      'No such session',
      'session does not exist',
      'invalid sessionId',
      '会话不存在',
    ]) {
      expect(isSessionGoneMessage(m)).toBe(true);
    }
    for (const m of ['not initialized', 'unknown provider route', '', 'timeout']) {
      expect(isSessionGoneMessage(m)).toBe(false);
    }
  });

  it('需要重建会话的识别（D1）：会话丢失 或 重启后“已存在”都算，无关的“已存在”不算', () => {
    // 会话丢失类（沿用 isSessionGoneMessage）
    for (const m of ['session does not exist', 'Session not found: cnv_1']) {
      expect(isSessionRebuildMessage(m)).toBe(true);
    }
    // A4 实测的取消中毒：session "…" already exists
    for (const m of ['session "cnv_538a6922" already exists', '会话 cnv_1 已存在', 'Session already exists']) {
      expect(isSessionRebuildMessage(m)).toBe(true);
    }
    // 不带会话上下文的“已存在”不能误判；未握手、超时也不是重建信号
    for (const m of ['file already exists', 'not initialized', 'timeout', '', 'unknown provider route']) {
      expect(isSessionRebuildMessage(m)).toBe(false);
    }
  });

  it('错误摘要：压成一行并按长度截断', () => {
    expect(errorSummary(undefined)).toBe(null);
    expect(errorSummary('')).toBe(null);
    expect(errorSummary('   \n  ')).toBe(null);
    expect(errorSummary('第一行\n第二行')).toBe('第一行 第二行');
    expect(errorSummary('x'.repeat(600), 500)).toHaveLength(501); // 500 字符 + 省略号
    expect(errorSummary('x'.repeat(600), 500)?.endsWith('…')).toBe(true);
  });
});

// ---------------------------------------------------------------------------
// W6.2 EngineSupervisor
// ---------------------------------------------------------------------------

describe('EngineSupervisor 熔断与恢复', () => {
  it('连续 3 次失败 → 熔断 → 期内换备用引擎 → 到期放开一次试探 → 再失败立刻重新熔断', () => {
    const health = new FakeHealth();
    const c = clock(T0);
    const trips: Array<{ id: string; until: Date }> = [];
    const sup = new EngineSupervisor({
      registry: fakeRegistry([fakeEngine('dsh'), fakeEngine('butler')]),
      health,
      fallbackId: 'butler',
      logger,
      now: c.now,
      onTrip: (id, until) => trips.push({ id, until }),
    });

    // 前两次不熔断
    sup.report('dsh', 'fail', '超时');
    sup.report('dsh', 'fail', '超时');
    expect(sup.pick('dsh').id).toBe('dsh');
    expect(trips).toHaveLength(0);

    // 第三次：熔断，窗口 5 分钟
    sup.report('dsh', 'fail', '崩了');
    expect(trips).toEqual([{ id: 'dsh', until: tripUntil(T0) }]);
    expect(sup.pick('dsh').id).toBe('butler');
    expect(health.rows.get('dsh')).toMatchObject({ failures: 3, lastError: '崩了' });
    expect(sup.status('dsh')).toMatchObject({
      failures: 3,
      tripped: true,
      fallbackEngineId: 'butler',
    });

    // 期内再次失败不叠加窗口，也不重复通知
    c.advance(60_000);
    sup.report('dsh', 'fail', '又崩了');
    expect(trips).toHaveLength(1);
    expect(health.rows.get('dsh')?.fallbackUntil).toBe(tripUntil(T0).toISOString());

    // 到期：放开一次半开试探
    c.advance(5 * 60_000);
    expect(sup.pick('dsh').id).toBe('dsh');
    // 试探又失败 → 立刻重新熔断（从当前时刻起算）
    sup.report('dsh', 'fail', '还是崩');
    expect(trips).toHaveLength(2);
    expect(sup.pick('dsh').id).toBe('butler');
    expect(health.rows.get('dsh')?.failures).toBe(5);
  });

  it('一轮正常就清零并立刻解除熔断', () => {
    const health = new FakeHealth();
    const c = clock(T0);
    const sup = new EngineSupervisor({
      registry: fakeRegistry([fakeEngine('dsh'), fakeEngine('butler')]),
      health,
      fallbackId: 'butler',
      logger,
      now: c.now,
    });
    for (let i = 0; i < 3; i++) sup.report('dsh', 'fail', 'boom');
    expect(sup.pick('dsh').id).toBe('butler');

    sup.report('dsh', 'ok');
    expect(health.rows.get('dsh')).toMatchObject({
      failures: 0,
      fallbackUntil: null,
      lastError: null,
    });
    expect(sup.pick('dsh').id).toBe('dsh');
  });

  it('干净的记录报 ok 不写库；取消由上层过滤后根本不会进来', () => {
    const health = new FakeHealth();
    const sup = new EngineSupervisor({
      registry: fakeRegistry([fakeEngine('butler')]),
      health,
      logger,
      now: () => T0,
    });
    const before = health.saves;
    sup.report('butler', 'ok');
    expect(health.saves).toBe(before);
    expect(turnOutcome({ status: 'cancelled' }, false)).toBe('ignore');
  });

  it('没配备用引擎、备用就是它自己、或备用没注册：只记账不换引擎', () => {
    const health = new FakeHealth();
    const registry = fakeRegistry([fakeEngine('dsh'), fakeEngine('butler')]);
    const mk = (fallbackId?: string) =>
      new EngineSupervisor({ registry, health, fallbackId, logger, now: () => T0 });
    const sup1 = mk(undefined);
    for (let i = 0; i < 3; i++) sup1.report('dsh', 'fail', 'boom');
    expect(sup1.pick('dsh').id).toBe('dsh');
    expect(sup1.status('dsh')).toMatchObject({
      tripped: true,
      failures: 3,
      fallbackEngineId: null,
    });

    const sup2 = mk('dsh');
    expect(sup2.pick('dsh').id).toBe('dsh');

    const sup3 = mk('ghost');
    expect(sup3.pick('dsh').id).toBe('dsh');
    expect(sup3.status('dsh')?.fallbackEngineId).toBe(null);
  });

  it('onTrip 抛错不影响记账', () => {
    const health = new FakeHealth();
    const sup = new EngineSupervisor({
      registry: fakeRegistry([fakeEngine('dsh'), fakeEngine('butler')]),
      health,
      fallbackId: 'butler',
      logger,
      now: () => T0,
      onTrip: () => {
        throw new Error('写日志失败');
      },
    });
    for (let i = 0; i < 3; i++) sup.report('dsh', 'fail', 'boom');
    expect(health.rows.get('dsh')).toMatchObject({ failures: 3 });
    expect(sup.pick('dsh').id).toBe('butler');
  });

  it('健康检查：恢复后提前解除熔断，不通过时不计入连续失败', async () => {
    const health = new FakeHealth();
    const c = clock(T0);
    let alive = false;
    const registry = fakeRegistry([
      fakeEngine('dsh', () => ({ ok: alive, detail: alive ? 'dsh 0.0.1' : '没起来' })),
      fakeEngine('butler'),
    ]);
    health.save({
      engineId: 'dsh',
      failures: 3,
      fallbackUntil: tripUntil(T0).toISOString(),
      lastError: '崩了',
    });
    const sup = new EngineSupervisor({
      registry,
      health,
      fallbackId: 'butler',
      logger,
      now: c.now,
    });
    expect(sup.pick('dsh').id).toBe('butler');

    await sup.checkHealth(); // 还是不健康：只更新 last_error，不加 failures
    expect(health.rows.get('dsh')).toMatchObject({ failures: 3, lastError: '没起来' });
    expect(sup.pick('dsh').id).toBe('butler');

    alive = true;
    c.advance(60_000);
    await sup.checkHealth();
    expect(health.rows.get('dsh')).toMatchObject({
      failures: 0,
      fallbackUntil: null,
      lastError: null,
    });
    expect(sup.pick('dsh').id).toBe('dsh');
  });

  it('健康检查按失败次数退避，没到点不重复探测', async () => {
    const health = new FakeHealth();
    const c = clock(T0);
    let probes = 0;
    const registry = fakeRegistry([
      fakeEngine('dsh', () => {
        probes++;
        return { ok: false, detail: 'down' };
      }),
    ]);
    // 把循环节拍压到 1ms，否则 60s 的下盖住了退避档位，看不出来在退避
    const sup = new EngineSupervisor({ registry, health, logger, now: c.now, healthIntervalMs: 1 });
    await sup.checkHealth();
    c.advance(500);
    await sup.checkHealth(); // 距上次不足 1s（nextBackoff(0)）
    expect(probes).toBe(1);
    c.advance(1000);
    await sup.checkHealth();
    expect(probes).toBe(2);
    // 记了 3 次失败后退避到 30s
    sup.report('dsh', 'fail', 'boom');
    sup.report('dsh', 'fail', 'boom');
    sup.report('dsh', 'fail', 'boom');
    c.advance(1000);
    await sup.checkHealth();
    expect(probes).toBe(2);
    c.advance(30_000);
    await sup.checkHealth();
    expect(probes).toBe(3);
  });

  it('startHealthLoop 重复调用只起一个定时器，stop 之后不再检查', async () => {
    const health = new FakeHealth();
    let probes = 0;
    const registry = fakeRegistry([
      fakeEngine('dsh', () => {
        probes++;
        return { ok: true };
      }),
    ]);
    const sup = new EngineSupervisor({ registry, health, logger, now: () => new Date() });
    sup.startHealthLoop(10);
    sup.startHealthLoop(10);
    await new Promise((r) => setTimeout(r, 80));
    sup.stop();
    const after = probes;
    await new Promise((r) => setTimeout(r, 60));
    expect(probes).toBe(after);
    expect(probes).toBeGreaterThan(0);
  });

  it('stop() 之后即使被直接调用，checkHealth 也不探测、不读写存储', async () => {
    // `hearthd doctor` 的崩法：子进程引擎留着 stdio 管道，事件循环空不出来，
    // 已 unref 的定时器在数据库关掉之后再跳一次。stop() 必须把这扇门关上。
    const health = new FakeHealth();
    let probes = 0;
    const registry = fakeRegistry([
      fakeEngine('dsh', () => {
        probes++;
        return { ok: false, detail: '没起来' };
      }),
    ]);
    const sup = new EngineSupervisor({ registry, health, logger, now: () => new Date() });
    sup.startHealthLoop(10);
    await new Promise((r) => setTimeout(r, 30));
    sup.stop();
    const afterStop = { probes, saves: health.saves };
    expect(afterStop.probes).toBeGreaterThan(0); // 停之前确实在跑

    await sup.checkHealth();
    expect(probes).toBe(afterStop.probes);
    expect(health.saves).toBe(afterStop.saves);
  });

  it('探测还挂在 await 上时 stop()：回来的那一轮不再写库', async () => {
    const health = new FakeHealth();
    let resolve!: (r: { ok: boolean; detail?: string }) => void;
    const slowEngine: AgentEngine = {
      ...fakeEngine('dsh'),
      health: () =>
        new Promise((r) => {
          resolve = r;
        }),
    };
    const sup = new EngineSupervisor({
      registry: fakeRegistry([slowEngine]),
      health,
      logger,
      now: () => T0,
    });
    const running = sup.checkHealth();
    sup.stop(); // 调用方以为停掉定时器就安全了，其实这一轮还在飞
    resolve({ ok: false, detail: '没起来' });
    await running;
    expect(health.saves).toBe(0);
  });

  it('startHealthLoop 可以在 stop 之后重新起来', async () => {
    const health = new FakeHealth();
    const c = clock(T0);
    let probes = 0;
    const registry = fakeRegistry([
      fakeEngine('dsh', () => {
        probes++;
        return { ok: true };
      }),
    ]);
    const sup = new EngineSupervisor({ registry, health, logger, now: c.now });
    sup.startHealthLoop(10);
    await new Promise((r) => setTimeout(r, 30));
    sup.stop();
    const before = probes;
    expect(before).toBeGreaterThan(0);
    // 退避最少隔 1s 才再探一次（dueFor），所以要把假时钟往前拨，不然第二轮到不了
    c.advance(1000);
    sup.startHealthLoop(10);
    await new Promise((r) => setTimeout(r, 30));
    sup.stop();
    expect(probes).toBeGreaterThan(before); // 旧的停止标记不能把重启后的循环也锁死
  });

  it('pick 不认识引擎时照旧抛错，不静默换人', () => {
    const sup = new EngineSupervisor({
      registry: fakeRegistry([fakeEngine('butler')]),
      health: new FakeHealth(),
      fallbackId: 'butler',
      logger,
      now: () => T0,
    });
    expect(() => sup.pick('ghost')).toThrow('没有这台引擎：ghost');
  });
});
