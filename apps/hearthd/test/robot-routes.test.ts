/**
 * 契约 I4（hearthd 一端）+ X3 robot-*：真实的技能网关（官方 MCP SDK 客户端）连真实的 kiro_ai_robots mcp_server 子进程，
 * 后面是一个用 node:http 写的假 robot_service。证明三件事：
 *   ① 协议兼容：SDK 客户端能 initialize、列出与 robot-tools.json 一致的工具、调用；
 *   ② 「不确认就不执行」：没有预演过的 plan_id、别人的 plan_id、重复执行都被拒，审计里有 confirmedVia；
 *   ③ 连不上时说人话（503 robot_unreachable）。
 * kiro_ai_robots/.venv 不存在时整组跳过（闸门 i4.hearthd_client 会因此失败，不会静默通过）。
 */
import { existsSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import type { Server } from 'node:http';
import { resolve } from 'node:path';
import { createLogger } from '@hearth/core';
import { SkillGateway, skillSpecSchema } from '@hearth/mcp-server';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { startFakeUpstream, startHearth } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

const KIRO = resolve(import.meta.dirname, '../../../../kiro_ai_robots');
const PY = resolve(KIRO, '.venv/bin/python');
const HAVE_KIRO = existsSync(PY);
const TOKEN = 'robot-test-token';

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;
let robotHttp: Server;
let robotUrl = '';
let gateway: SkillGateway;
const submitted: string[] = [];
let state = 'idle';

function startFakeRobot(): Promise<void> {
  robotHttp = createServer((req, res) => {
    const send = (code: number, obj: unknown) => {
      res.writeHead(code, { 'content-type': 'application/json' });
      res.end(JSON.stringify(obj));
    };
    if (req.headers.authorization !== `Bearer ${TOKEN}`) return send(401, { error: 'unauthorized' });
    let raw = '';
    req.on('data', (c) => (raw += c));
    req.on('end', () => {
      const body = raw ? (JSON.parse(raw) as Record<string, string>) : {};
      if (req.method === 'GET' && req.url === '/status') return send(200, { state, current: state === 'working' ? { id: 't0001', instruction: submitted.at(-1), status: 'running' } : null, queue: [], recent: [], pose: { x_m: 1 }, battery: { soc: 0.9 } });
      if (req.method === 'POST' && req.url === '/tasks/plan') return send(200, { instruction: body['instruction'], steps: [{ skill: 'navigate_to', say: '去餐桌' }, { skill: 'pick', say: '拿起杯子' }], summary: '去餐桌拿杯子' });
      if (req.method === 'POST' && req.url === '/tasks') {
        submitted.push(String(body['instruction']));
        state = 'working';
        return send(201, { id: 't0001', instruction: body['instruction'], status: 'queued' });
      }
      if (req.method === 'DELETE' && req.url?.startsWith('/tasks/')) {
        state = 'idle';
        return send(200, { ok: true });
      }
      return send(404, { error: 'not_found' });
    });
  });
  return new Promise((ok) => robotHttp.listen(0, '127.0.0.1', () => {
    const a = robotHttp.address();
    robotUrl = `http://127.0.0.1:${typeof a === 'object' && a ? a.port : 0}`;
    ok();
  }));
}

const api = (method: 'GET' | 'POST', url: string, payload?: unknown, token = t.deviceToken) =>
  t.app.inject({ method, url, headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' }, ...(payload !== undefined ? { payload: JSON.stringify(payload) } : {}) });

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('好的');
  cloud = await startFakeUpstream('好的');
  t = await startHearth({ home, cloud });
  if (!HAVE_KIRO) return;
  await startFakeRobot();
  gateway = new SkillGateway({ logger: createLogger({ level: 'silent' }), secret: (n) => (n === 'EMB_ROBOT_TOKEN' ? TOKEN : undefined) });
  const spec = skillSpecSchema.parse({
    id: 'robot', kind: 'mcp-stdio', command: [PY, '-m', 'emb_apps.mcp_server'], secrets: ['EMB_ROBOT_TOKEN'],
    env: { EMB_ROBOT_URL: robotUrl, PYTHONPATH: resolve(KIRO, 'packages/emb_apps/src') },
    tools: { list_skills: { effects: ['read'] }, status: { effects: ['read'] }, run_task: { effects: ['others', 'irreversible'] }, snapshot: { effects: ['read'] }, stop: { effects: ['local'] } },
  });
  await gateway.sync([spec]);
  t.ctx.robot = { available: () => gateway.has('robot'), call: (tool, args) => gateway.callRaw('robot', tool, args) };
}, 60_000);

afterAll(async () => {
  await gateway?.close();
  robotHttp?.close();
  await t.close();
  await home.close();
  await cloud.close();
});

describe.skipIf(!HAVE_KIRO)('机器人：hearthd 技能网关 ↔ kiro mcp_server', () => {
  it('SDK 客户端列出的工具与 robot-tools.json 一致；风险等级按 effects', () => {
    const want = (JSON.parse(readFileSync(resolve(import.meta.dirname, '../../../contracts/system/i4/robot-tools.json'), 'utf8')) as { tools: Array<{ name: string }> }).tools.map((x) => `skill_robot__${x.name}`);
    const tools = gateway.tools();
    expect(tools.map((x) => x.name).sort()).toEqual(want.sort());
    expect(tools.find((x) => x.name === 'skill_robot__run_task')?.risk).toBe('external');
    expect(tools.find((x) => x.name === 'skill_robot__status')?.risk).toBe('read');
  });

  it('/me 声明 robot；status 不含位姿', async () => {
    expect(((await api('GET', '/api/v1/me')).json() as { contracts: Record<string, number> }).contracts['robot']).toBe(1);
    const s = await api('GET', '/api/v1/robot/status');
    expect(s.statusCode).toBe(200);
    const body = s.json() as Record<string, unknown>;
    expect(body['state']).toBe('IDLE');
    expect(body['battery_pct']).toBe(90);
    expect(body).not.toHaveProperty('pose');
  });

  it('不确认就不执行：预演不下任务；没预演 / 重复执行都被拒；确认后执行一次；审计带 confirmedVia', async () => {
    const plan = await api('POST', '/api/v1/robot/plan', { instruction: '把杯子拿到客厅' });
    expect(plan.statusCode).toBe(200);
    const p = plan.json() as { plan_id: string; steps: Array<{ say: string }> };
    expect(p.steps.map((s) => s.say)).toEqual(['去餐桌', '拿起杯子']);
    expect(submitted).toHaveLength(0);

    expect((await api('POST', '/api/v1/robot/run', { plan_id: 'p-deadbeef', pending_id: 'x' })).statusCode).toBe(400);
    expect((await api('POST', '/api/v1/robot/run', { plan_id: p.plan_id })).statusCode).toBe(400); // 缺 pending_id
    const run = await api('POST', '/api/v1/robot/run', { plan_id: p.plan_id, pending_id: 'pending-42' });
    expect(run.statusCode).toBe(200);
    expect(run.json()).toMatchObject({ status: 'queued' });
    expect(submitted).toEqual(['把杯子拿到客厅']);
    expect((await api('POST', '/api/v1/robot/run', { plan_id: p.plan_id, pending_id: 'pending-42' })).statusCode).toBe(400);
    expect(submitted).toHaveLength(1);

    const rows = t.rt.store.db.prepare("SELECT action, decision, detail_json FROM audit WHERE action LIKE 'robot.%' ORDER BY ts").all() as Array<{ action: string; decision: string; detail_json: string }>;
    const ok = rows.find((r) => r.action === 'robot.run' && r.decision === 'ok');
    expect(JSON.parse(ok!.detail_json)['confirmedVia']).toBe('phone-pending:pending-42');
    expect(rows.filter((r) => r.action === 'robot.run' && r.decision === 'denied').length).toBeGreaterThanOrEqual(2);
  });

  it('stop 立即生效', async () => {
    const r = await api('POST', '/api/v1/robot/stop', {});
    expect(r.statusCode).toBe(200);
    const b = r.json() as { stopped: boolean; method: string; elapsed_ms: number };
    expect(b.stopped).toBe(true);
    expect(b.elapsed_ms).toBeLessThanOrEqual(1000);
  });

  it('机器人服务挂了：503 + 人话', async () => {
    robotHttp.close();
    await new Promise((ok) => setTimeout(ok, 100));
    const s = await api('GET', '/api/v1/robot/status');
    expect(s.statusCode).toBe(503);
    expect((s.json() as { message: string }).message).toContain('连不上');
  });
});

describe('机器人：没有接入时', () => {
  it('ctx.robot 不可用 → 503', async () => {
    const saved = t.ctx.robot;
    t.ctx.robot = { available: () => false, call: async () => ({ isError: true, text: '{}' }) };
    expect((await api('GET', '/api/v1/robot/status')).statusCode).toBe(503);
    t.ctx.robot = saved;
  });
});
