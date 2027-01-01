/**
 * 契约 I1（hearthd 一端）：手机副本 → 训练 inbox。示例副本在 ai_app/contracts/system/i1/。
 * 走真实链路：手机经 /api/v1/replica/push 推副本 → exportInbox 写 inbox → 检查行结构、分级、排除计数、清单 sha256、游标幂等。
 * 采集端：ai_faminy_llm tests/unit/test_hearth_collector.py；跨仓库往返：contracts/gate/i1_roundtrip.py。
 */
import { createHash } from 'node:crypto';
import { copyFileSync, mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { buildI1Lines, exportInbox } from '@hearth/gateway';
import { startFakeUpstream, startHearth } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

const EX = resolve(import.meta.dirname, '../../../contracts/system/i1/examples');
let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;
let dir: string;

const rec = (id: string, kind: string, title: string, extra: Record<string, unknown> = {}, at = 1761480000000) => ({
  id, kind, status: 'open', title, body: '', due: null, amountCents: null, source: 'agent', sourceRef: null, dedupe: null, data: {}, createdAt: at, updatedAt: at, ...extra,
});
const op = (tbl: string, pk: string, row: Record<string, unknown> | null, ms: number) => ({
  opId: `dev-test01:${tbl}:${pk}:${ms}`, hlc: `${ms}-00000-dev-test01`, tbl, pk, kind: row ? 'upsert' : 'delete', row,
});

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('好的');
  cloud = await startFakeUpstream('好的');
  t = await startHearth({ home, cloud });
  dir = mkdtempSync(join(tmpdir(), 'i1-'));
  const ops = [
    op('rec', 'f-1', rec('f-1', 'fact', '小宇对花生过敏'), 1761480000001),
    op('rec', 'rem:9', rec('rem:9', 'reminder', '给妈打电话', { due: 1761523200000, body: '13812345678' }), 1761480000002),
    op('rec', 'm-1', rec('m-1', 'matter', '信用卡账单3200元24号前还'), 1761480000003),
    op('rec', 'p-1', rec('p-1', 'fact', '支付密码：889900'), 1761480000004), // secret → 不导
    op('rec', 'i-1', rec('i-1', 'insight', '你最近睡得晚'), 1761480000005), // 模型生成 → 不导
    op('rec', 'tx-1', rec('tx-1', 'txn', '午饭', { amountCents: -3500, due: Date.parse('2026-10-08T12:00:00Z') }), 1761480000006),
    op('rec', 'tx-2', rec('tx-2', 'txn', '超市', { amountCents: -12850, due: Date.parse('2026-10-09T12:00:00Z') }), 1761480000007),
    op('rec', 'fb-1', rec('fb-1', 'feedback', '今日卡片：本周开销', { data: { useful: true, target: 'card:spend' } }), 1761480000008),
    op('chunk', 'note-1', { id: 'note-1', source: 'note', title: '国庆', date: '2026-10-02', sensitivity: 'family', text: '国庆去了千岛湖', createdAt: 1761480000009 }, 1761480000009),
    op('chunk', 'sms-1', { id: 'sms-1', source: 'sms', title: '短信', date: '2026-10-02', sensitivity: 'private', text: '验证码 1234', createdAt: 1761480000010 }, 1761480000010), // 第三方 → 不导
  ];
  const r = await t.app.inject({ method: 'POST', url: '/api/v1/replica/push', headers: { authorization: `Bearer ${t.deviceToken}`, 'content-type': 'application/json' }, payload: JSON.stringify({ deviceId: 'dev-test01', ops }) });
  expect(r.statusCode).toBe(200);
});
afterAll(async () => {
  await t.close();
  await home.close();
  await cloud.close();
  // 闸门 i1_roundtrip.py 设 I1_KEEP_DIR：把导出的批次留给采集端做跨仓库往返
  const keep = process.env['I1_KEEP_DIR'];
  if (keep) for (const f of readdirSync(dir)) copyFileSync(join(dir, f), join(keep, f));
  rmSync(dir, { recursive: true, force: true });
});

const sameKeys = (example: Record<string, unknown>, actual: Record<string, unknown>) => {
  const want = Object.keys(example).filter((k) => k !== 'feedback').sort();
  return want.filter((k) => !(k in actual));
};

describe('I1 导出', () => {
  it('没映射作者的成员不导出（只计数）', () => {
    const rows = t.rt.store.phoneHub.rows(t.householdId);
    const { lines, excluded } = buildI1Lines(rows, { authors: {}, ownerId: t.ownerId });
    expect(lines).toHaveLength(0);
    expect(excluded.unmapped_author).toBeGreaterThan(0);
  });

  it('导出一批：行结构合契约、分级正确、secret 和模型生成的不导、收支按月汇总', () => {
    const now = new Date('2026-10-26T18:30:00Z');
    const r = exportInbox(t.rt.store, t.householdId, dir, { authors: { owner: 'dad' }, ownerId: t.ownerId, now });
    expect(r.file).toBe('hearth-20261026.jsonl');
    expect(r.excluded.secret).toBe(1);
    const raw = readFileSync(join(dir, r.file!), 'utf8');
    const lines = raw.trim().split('\n').map((l) => JSON.parse(l) as Record<string, unknown>);
    const example = JSON.parse(readFileSync(join(EX, 'valid-i1-line--note.jsonl'), 'utf8').split('\n')[0]!) as Record<string, unknown>;
    for (const l of lines) {
      expect(sameKeys(example, l), JSON.stringify(l)).toEqual([]);
      expect(l['schema']).toBe('hearth.i1/1');
      expect(String(l['id'])).toMatch(/^hearth:(rec|chunk|feedback):[A-Za-z0-9:_#.-]{1,120}@\d{13}$/);
      expect(['public', 'family', 'private']).toContain(l['sensitivity']);
      expect(String(l['text'])).not.toContain('889900');
    }
    const byKind = (k: string) => lines.filter((l) => l['kind'] === k);
    expect(byKind('fact').map((l) => l['text'])).toEqual(['小宇对花生过敏']);
    expect(byKind('fact')[0]?.['sensitivity']).toBe('private');
    const reminder = byKind('reminder')[0]!;
    expect(reminder['sensitivity']).toBe('private'); // 带手机号 → 按规则升级
    expect(reminder['occurred_at']).toBe(new Date(1761523200000).toISOString());
    expect(byKind('note').map((l) => l['text']).sort()).toEqual(['信用卡账单3200元24号前还', '国庆：国庆去了千岛湖'].sort());
    expect(byKind('txn_month').map((l) => l['text'])).toEqual(['2026-10 家庭记账合计 163.5 元（共 2 笔）']);
    expect(byKind('feedback')[0]?.['feedback']).toEqual({ useful: true, target: 'card:spend' });
    expect(lines.some((l) => String(l['text']).includes('睡得晚') || String(l['text']).includes('验证码'))).toBe(false);

    const m = JSON.parse(readFileSync(join(dir, 'hearth-20261026.manifest.json'), 'utf8')) as Record<string, unknown>;
    expect(m['schema']).toBe('hearth.i1-batch/1');
    expect(m['count']).toBe(lines.length);
    expect(m['sha256']).toBe(createHash('sha256').update(raw).digest('hex'));
    expect(m['excluded']).toEqual(r.excluded);
  });

  it('游标：再跑一次没有新内容就不写文件；同一天有新内容写 -2', async () => {
    const now = new Date('2026-10-26T19:00:00Z');
    expect(exportInbox(t.rt.store, t.householdId, dir, { authors: { owner: 'dad' }, ownerId: t.ownerId, now }).file).toBeNull();
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/replica/push', headers: { authorization: `Bearer ${t.deviceToken}`, 'content-type': 'application/json' }, payload: JSON.stringify({ deviceId: 'dev-test01', ops: [op('rec', 'f-2', rec('f-2', 'fact', '奶奶的生日是腊月初八'), 1761480000100)] }) });
    expect(r.statusCode).toBe(200);
    const again = exportInbox(t.rt.store, t.householdId, dir, { authors: { owner: 'dad' }, ownerId: t.ownerId, now });
    expect(again.file).toBe('hearth-20261026-2.jsonl');
    expect(again.count).toBe(1);
    expect(readdirSync(dir).filter((f) => f.endsWith('.tmp'))).toEqual([]);
  });
});
