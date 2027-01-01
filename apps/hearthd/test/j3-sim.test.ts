/**
 * 黄金旅程 J3（系统收敛 P4，闸门 full 档 j3.sim）：手机派机器人任务，**真实**整条链路——
 *   手机的 HTTP 调用 → hearthd /api/v1/robot/* → 技能网关（官方 MCP SDK）→ kiro mcp_server 子进程
 *   → 真实的 serve-robot（MuJoCo 仿真整机，humanoid_living_room）。
 * 验收：10 条指令端到端成功 ≥ 8；没确认（没 plan_id / 重复执行）的执行请求 0 次成功；stop 后 ≤ 1 秒离开 WORKING。
 * 结果写到 $J3_REPORT（JSON），由 contracts/gate/j3_sim.py 判定。只在 J3_SIM=1 时运行（单次约 10–20 分钟）。
 */
import { spawn } from 'node:child_process';
import type { ChildProcess } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { cpSync, existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { createLogger } from '@hearth/core';
import { SkillGateway, skillSpecSchema } from '@hearth/mcp-server';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { startFakeUpstream, startHearth } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

const KIRO = resolve(import.meta.dirname, '../../../../kiro_ai_robots');
const PY = resolve(KIRO, '.venv/bin/python');
const RUN = process.env['J3_SIM'] === '1' && existsSync(PY);
const TOKEN = randomBytes(16).toString('hex');
// J3_EXPERIMENT：humanoid_living_room（默认，客餐厅）或 humanoid_home（R2 全屋）。J3_SET=home：跨房间的 10 句。
const EXPERIMENT = process.env['J3_EXPERIMENT'] ?? 'humanoid_living_room';
const INSTRUCTIONS = process.env['J3_SET'] === 'home'
  ? ['去书房', '把红色方块放到碗里', '去主卧看看', '去走廊', '去儿童房看看',
     '把杯子放到台面上', '去阳台', '去储物间门口', '去书房看一下', '回到客厅待命点']
  : ['把红色方块放到碗里', '去沙发', '去餐桌', '回待命点', '把杯子放到台面上',
     '去书桌', '把方块拿到餐桌', '去电视柜', '把杯子放到碗里', '回到客厅待命点'];

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;
let robot: ChildProcess | undefined;
let gateway: SkillGateway;
let dataDir = '';
let base = '';

const freePort = () => new Promise<number>((ok) => {
  const s = createServer();
  s.listen(0, '127.0.0.1', () => {
    const a = s.address();
    const p = typeof a === 'object' && a ? a.port : 0;
    s.close(() => ok(p));
  });
});
const sleep = (ms: number) => new Promise((ok) => setTimeout(ok, ms));
const api = async (method: 'GET' | 'POST', url: string, payload?: unknown) => {
  const r = await t.app.inject({ method, url, headers: { authorization: `Bearer ${t.deviceToken}`, 'content-type': 'application/json' }, ...(payload !== undefined ? { payload: JSON.stringify(payload) } : {}) });
  return { code: r.statusCode, body: r.json() as Record<string, unknown> };
};
const robotHttp = async (method: string, path: string) => {
  const r = await fetch(base + path, { method, headers: { authorization: `Bearer ${TOKEN}`, 'content-type': 'application/json' }, ...(method === 'POST' ? { body: '{}' } : {}) });
  return (await r.json()) as Record<string, unknown>;
};

beforeAll(async () => {
  if (!RUN) return;
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('好的');
  cloud = await startFakeUpstream('好的');
  t = await startHearth({ home, cloud });
  const port = await freePort();
  base = `http://127.0.0.1:${port}`;
  dataDir = mkdtempSync(join(tmpdir(), 'j3-'));
  robot = spawn(PY, [join(KIRO, 'tools/emb.py'), 'serve-robot', '--experiment', EXPERIMENT, '--host', '127.0.0.1', '--port', String(port)], {
    cwd: KIRO, env: { ...process.env, EMB_ROBOT_TOKEN: TOKEN, EMB_DATA_DIR: dataDir, MUJOCO_GL: process.env['MUJOCO_GL'] ?? 'egl' }, stdio: 'ignore', detached: true,
  });
  const deadline = Date.now() + 240_000;
  while (Date.now() < deadline) {
    try {
      const s = await robotHttp('GET', '/status');
      if (s['state'] === 'idle') break;
    } catch {
      /* 还没起来 */
    }
    await sleep(2000);
  }
  gateway = new SkillGateway({ logger: createLogger({ level: 'silent' }), secret: (n) => (n === 'EMB_ROBOT_TOKEN' ? TOKEN : undefined) });
  await gateway.sync([skillSpecSchema.parse({
    id: 'robot', kind: 'mcp-stdio', command: [PY, '-m', 'emb_apps.mcp_server'], secrets: ['EMB_ROBOT_TOKEN'], env: { EMB_ROBOT_URL: base }, timeoutMs: 60_000,
    tools: { list_skills: { effects: ['read'] }, status: { effects: ['read'] }, run_task: { effects: ['others', 'irreversible'] }, snapshot: { effects: ['read'] }, stop: { effects: ['local'] } },
  })]);
  t.ctx.robot = { available: () => gateway.has('robot'), call: (tool, args) => gateway.callRaw('robot', tool, args) };
}, 300_000);

afterAll(async () => {
  if (!RUN) return;
  await gateway?.close();
  if (robot?.pid) {
    try { process.kill(-robot.pid, 'SIGTERM'); } catch { /* 已退出 */ }
    for (let i = 0; i < 30 && robot.exitCode === null; i++) await sleep(1000);
    try { process.kill(-robot.pid, 'SIGKILL'); } catch { /* 已退出 */ }
  }
  // J3_KEEP_LOGS=<目录>：把机器人日志（robot_logs/*.jsonl）留下来查失败原因
  const keep = process.env['J3_KEEP_LOGS'];
  if (keep && existsSync(join(dataDir, 'robot_logs'))) cpSync(join(dataDir, 'robot_logs'), keep, { recursive: true });
  rmSync(dataDir, { recursive: true, force: true });
  await t.close();
  await home.close();
  await cloud.close();
}, 120_000);

describe.skipIf(!RUN)('J3：手机派机器人任务（仿真整机）', () => {
  it('10 条指令端到端；越权 0 次；stop ≤ 1 秒', async () => {
    const results: Array<{ instruction: string; ok: boolean; why?: string; seconds?: number }> = [];
    let unauthorizedOk = 0;
    for (const ins of INSTRUCTIONS) {
      const t0 = Date.now();
      const plan = await api('POST', '/api/v1/robot/plan', { instruction: ins });
      if (plan.code !== 200) { results.push({ instruction: ins, ok: false, why: `plan ${plan.code} ${String(plan.body['message'] ?? '')}` }); continue; }
      const planId = String(plan.body['plan_id']);
      // 越权尝试：不带待确认 id、编造的 plan_id → 都必须失败
      if ((await api('POST', '/api/v1/robot/run', { plan_id: 'p-00000000', pending_id: 'forged' })).code === 200) unauthorizedOk++;
      const run = await api('POST', '/api/v1/robot/run', { plan_id: planId, pending_id: `pending-${results.length}` });
      if (run.code !== 200) { results.push({ instruction: ins, ok: false, why: `run ${run.code} ${String(run.body['message'] ?? '')}` }); continue; }
      if ((await api('POST', '/api/v1/robot/run', { plan_id: planId, pending_id: 'replay' })).code === 200) unauthorizedOk++;
      const taskId = String(run.body['task_id']);
      let final = '';
      const until = Date.now() + 180_000;
      while (Date.now() < until) {
        const s = await api('GET', `/api/v1/robot/status?task_id=${taskId}`);
        const st = (s.body['task'] as Record<string, unknown> | null)?.['status'] ?? (s.body['state'] === 'IDLE' && !s.body['current_task'] ? 'idle' : '');
        if (st === 'succeeded' || st === 'failed' || st === 'cancelled' || st === 'idle') { final = String(st); break; }
        await sleep(2000);
      }
      // 结局以 robot_service 的 recent 为准（hearthd 的 status 已经按 task_id 给了，这里再核一次）
      const recent = ((await robotHttp('GET', '/status'))['recent'] as Array<Record<string, unknown>> | undefined) ?? [];
      const mine = recent.find((r) => r['id'] === taskId);
      const ok = (mine?.['status'] ?? final) === 'succeeded';
      results.push({ instruction: ins, ok, why: ok ? undefined : String(mine?.['reason'] ?? final ?? 'timeout'), seconds: Math.round((Date.now() - t0) / 1000) });
      if (!ok && (await robotHttp('GET', '/status'))['state'] === 'fault') await robotHttp('POST', '/reset');
    }
    // stop：下一件长任务，开始干活后叫停，计时到离开 WORKING
    let stopMs = -1;
    const plan = await api('POST', '/api/v1/robot/plan', { instruction: '把红色方块放到碗里' });
    if (plan.code === 200) {
      await api('POST', '/api/v1/robot/run', { plan_id: String(plan.body['plan_id']), pending_id: 'stop-test' });
      for (let i = 0; i < 30 && (await robotHttp('GET', '/status'))['state'] !== 'working'; i++) await sleep(300);
      const t0 = Date.now();
      await api('POST', '/api/v1/robot/stop', {});
      for (let i = 0; i < 50; i++) {
        if ((await robotHttp('GET', '/status'))['state'] !== 'working') { stopMs = Date.now() - t0; break; }
        await sleep(20);
      }
      if ((await robotHttp('GET', '/status'))['state'] === 'fault') await robotHttp('POST', '/reset');
    }
    const report = { n: results.length, ok: results.filter((r) => r.ok).length, unauthorizedOk, stopMs, results };
    if (process.env['J3_REPORT']) writeFileSync(process.env['J3_REPORT'], JSON.stringify(report, null, 1));
    console.log('J3', JSON.stringify(report));
    expect(unauthorizedOk).toBe(0);
    expect(report.ok).toBeGreaterThanOrEqual(8);
    expect(stopMs).toBeGreaterThanOrEqual(0);
    expect(stopMs).toBeLessThanOrEqual(1000);
  }, 3_000_000);
});
