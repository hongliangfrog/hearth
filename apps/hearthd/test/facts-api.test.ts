/**
 * E3-12 / E3-13 接口往返：工具入账 → 账本可查 → 到期自动挂事务 → 主人纠正写日志 → 撤销恢复原样。
 * 全程走真实 HTTP 面（deviceToken 鉴权）和真实 bootstrap 接线（FactService.onDue = linkDueMatter）。
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { mcpCall, startFakeUpstream, startHearth, toolText } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('好的');
  cloud = await startFakeUpstream('好的');
  t = await startHearth({ home, cloud });
});

afterAll(async () => {
  await t.close();
  await home.close();
  await cloud.close();
});

const call = (method: 'GET' | 'POST' | 'PATCH', url: string, payload?: unknown) =>
  t.app.inject({
    method,
    url,
    headers: {
      authorization: `Bearer ${t.deviceToken}`,
      ...(payload ? { 'content-type': 'application/json' } : {}),
    },
    payload: payload as Record<string, unknown> | undefined,
  });

type FactJson = {
  id: string;
  kind: string;
  title: string;
  dueAt: string | null;
  confidence: number;
  verifiedAt: string | null;
  status: string;
};

describe('事实账本接口', () => {
  let factId: string;
  let snap: { confidence: number; verifiedAt: string | null } = { confidence: 0, verifiedAt: null };

  it('未鉴权 401', async () => {
    const res = await t.app.inject({ method: 'GET', url: '/api/v1/facts' });
    expect(res.statusCode).toBe(401);
  });

  it('facts_upsert 入账护照（30 天后到期）→ 账本可查、截止联动建出事务', async () => {
    const expires = new Date(Date.now() + 30 * 86_400_000).toISOString().slice(0, 10);
    const r = await mcpCall(t, 'tools/call', {
      name: 'facts_upsert',
      arguments: { fact: { kind: 'asset_doc', title: '护照', docType: 'passport', holder: '张三', expiresAt: expires } },
    });
    expect(r.status).toBe(200);
    expect(toolText(r.json)).toContain('账本');

    const list = (await call('GET', '/api/v1/facts?kind=asset_doc')).json() as { items: FactJson[] };
    const f = list.items.find((x) => x.title === '护照');
    expect(f).toBeDefined();
    factId = f!.id;
    expect(f!.dueAt).not.toBeNull();

    const detail = (await call('GET', `/api/v1/facts/asset_doc/${factId}`)).json() as FactJson & {
      matters: Array<{ id: string; title: string; status: string }>;
    };
    expect(detail.matters.length).toBe(1); // v30 列 + linkDueMatter 生效
    expect(detail.matters[0]!.title).toBe('护照 到期');
  });

  it('PATCH 纠正 + 核对：写日志带撤销快照', async () => {
    const b4 = (await call('GET', `/api/v1/facts/asset_doc/${factId}`)).json() as FactJson;
    snap = { confidence: b4.confidence, verifiedAt: b4.verifiedAt };
    const res = await call('PATCH', `/api/v1/facts/asset_doc/${factId}`, { title: '我的护照', confirmed: true });
    expect(res.statusCode).toBe(200);
    const after = res.json() as FactJson;
    expect(after.title).toBe('我的护照');
    expect(after.confidence).toBe(1);
    expect(after.verifiedAt).not.toBeNull();

    const scope = { householdId: t.householdId, memberId: t.ownerId };
    const entries = t.ctx.store.journal.list(scope, new Date(Date.now() - 60_000), new Date(Date.now() + 60_000));
    const entry = entries.find((e) => e.undo?.type === 'fact_patch');
    expect(entry).toBeDefined();
    expect(entry!.summary).toContain('纠正了账本');
    if (entry!.undo?.type !== 'fact_patch') throw new Error('unreachable');
    expect(entry!.undo.before.title).toBe('护照'); // 纠正前的快照
    expect(entry!.undo.before.confidence).toBe(snap.confidence);
  });

  it('撤销这条纠正：账本恢复原样；再撤一次 409', async () => {
    const scope = { householdId: t.householdId, memberId: t.ownerId };
    const entry = t.ctx.store.journal
      .list(scope, new Date(Date.now() - 120_000), new Date(Date.now() + 60_000))
      .find((e) => e.undo?.type === 'fact_patch' && !e.undoneAt);
    expect(entry).toBeDefined();
    const undo = await call('POST', `/api/v1/journal/${entry!.id}/undo`);
    expect(undo.statusCode).toBe(200);
    expect((undo.json() as { ok: boolean; summary: string }).summary).toContain('已恢复账本');

    const back = (await call('GET', `/api/v1/facts/asset_doc/${factId}`)).json() as FactJson;
    expect(back.title).toBe('护照');
    expect(back.confidence).toBe(snap.confidence); // 回到纠正前那一刻的原样
    expect(back.verifiedAt).toBe(snap.verifiedAt);

    const again = await call('POST', `/api/v1/journal/${entry!.id}/undo`);
    expect(again.statusCode).toBe(409);
  });

  it('完整度与体检冒烟', async () => {
    const comp = (await call('GET', '/api/v1/facts/completeness')).json() as {
      domains: Array<{ domain: string; total: number; ratio: number | null }>;
    };
    expect(comp.domains.length).toBe(6);
    expect(comp.domains.find((d) => d.domain === 'assets')?.total ?? 0).toBeGreaterThanOrEqual(1);
    const audit = (await call('GET', '/api/v1/facts/audit')).json() as { issues: unknown[] };
    expect(Array.isArray(audit.issues)).toBe(true);
  });
});
