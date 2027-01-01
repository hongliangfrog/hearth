/**
 * 契约 X3（hearthd 一端）：ai_app/contracts/system/x3/ 是工作区 contracts/x3/ 的副本。
 *
 * ① 每个 valid 示例能被生产代码的 zod schema 解析、每个 invalid 示例被拒；
 * ② 用真实的 app 打一遍家庭枢纽接口：副本推送（幂等、HLC 大者胜、live 删除）、状态、备份密钥托管（仅管理员）、加密备份（校验值、保留 7 份）；
 * ③ /api/v1/me 带能力协商字段，响应结构覆盖示例的字段。
 * 手机一端：core/data/src/test/.../brain/X3ContractTest.kt。
 */
import { createHash, randomBytes } from 'node:crypto';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { backupBlobBody, backupKeyBody, replicaPushBody } from '@hearth/gateway';
import type { ZodTypeAny } from 'zod';
import { startFakeUpstream, startHearth } from './helpers.js';
import type { FakeUpstream, TestApp } from './helpers.js';

const DIR = resolve(import.meta.dirname, '../../../contracts/system/x3/examples');
const ex = (name: string) => JSON.parse(readFileSync(resolve(DIR, name), 'utf8')) as Record<string, unknown>;

let home: FakeUpstream;
let cloud: FakeUpstream;
let t: TestApp;
let memberToken: string;

beforeAll(async () => {
  process.env['FAKE_ENGINE_KEY'] = 'fake-engine-key';
  home = await startFakeUpstream('好的');
  cloud = await startFakeUpstream('好的');
  t = await startHearth({ home, cloud });
  // 一位非管理员家人
  const db = t.rt.store.db;
  const hh = t.householdId;
  db.prepare('INSERT INTO member (id, household_id, name, role, created_at) VALUES (?, ?, ?, ?, ?)').run('m-kid', hh, '小宇', 'adult', new Date().toISOString());
  memberToken = t.rt.store.tokens.issue({ kind: 'device', householdId: hh, memberId: 'm-kid', label: 'kid phone', scopes: ['api'] }).token;
});
afterAll(async () => {
  await t.close();
  await home.close();
  await cloud.close();
});

const call = (method: 'GET' | 'POST' | 'PUT', url: string, payload?: unknown, token = t.deviceToken) =>
  t.app.inject({ method, url, headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' }, ...(payload !== undefined ? { payload: JSON.stringify(payload) } : {}) });

/** 示例的每个键都要出现在实际响应里，且 JSON 类型相同（数组按第一个元素递归）。 */
function sameShape(example: unknown, actual: unknown, path = '$'): string[] {
  const type = (v: unknown) => (v === null ? 'null' : Array.isArray(v) ? 'array' : typeof v);
  if (example === null || actual === null) return [];
  if (type(example) !== type(actual)) return [`${path}: 示例 ${type(example)}，实际 ${type(actual)}`];
  if (Array.isArray(example) && Array.isArray(actual)) return example.length && actual.length ? sameShape(example[0], actual[0], `${path}[0]`) : [];
  if (type(example) === 'object') {
    const e = example as Record<string, unknown>;
    const a = actual as Record<string, unknown>;
    return Object.keys(e).flatMap((k) => (k in a ? sameShape(e[k], a[k], `${path}.${k}`) : [`${path}.${k}: 响应里没有`]));
  }
  return [];
}

describe('X3 示例 ↔ 生产 zod schema', () => {
  const schemas: Record<string, ZodTypeAny> = {
    'replica-push.request': replicaPushBody,
    'backup-blob.request': backupBlobBody,
    'backup-key': backupKeyBody,
  };
  const files = readdirSync(DIR);
  for (const [stem, schema] of Object.entries(schemas)) {
    const mine = files.filter((f) => f.includes(`-${stem}--`));
    it(`${stem}：${mine.length} 个示例`, () => {
      expect(mine.some((f) => f.startsWith('valid-'))).toBe(true);
      expect(mine.some((f) => f.startsWith('invalid-'))).toBe(true);
      for (const f of mine) expect(schema.safeParse(ex(f)).success, f).toBe(f.startsWith('valid-'));
    });
  }
});

describe('X3 家庭枢纽接口', () => {
  it('/api/v1/me 带能力协商', async () => {
    const r = await call('GET', '/api/v1/me');
    expect(r.statusCode).toBe(200);
    const body = r.json() as { contracts?: Record<string, number> };
    expect(body.contracts).toMatchObject({ x3: 1, replica: 1, backup: 1 });
    expect(sameShape(ex('valid-me.response--basic.json'), body).filter((e) => !e.includes('robot'))).toEqual([]);
  });

  it('副本推送：示例被接受；重推幂等；旧 HLC 记 stale；live 删除手机已删的行', async () => {
    const push = ex('valid-replica-push.request--mixed.json');
    const r1 = await call('POST', '/api/v1/replica/push', push);
    expect(r1.statusCode).toBe(200);
    const b1 = r1.json() as Record<string, unknown>;
    expect(sameShape(ex('valid-replica-push.response--basic.json'), b1)).toEqual([]);
    expect(b1).toMatchObject({ accepted: 4, duplicate: 0, stale: 0, rejected: [] });

    const r2 = (await call('POST', '/api/v1/replica/push', push)).json() as Record<string, number>;
    expect(r2).toMatchObject({ accepted: 0, duplicate: 4 });

    const ops = push['ops'] as Array<Record<string, unknown>>;
    const old = { ...ops[0], opId: 'dev-1a2b3c:rec:r-7f3a:old', hlc: '1761400000000-00000-dev-1a2b3c' };
    const r3 = (await call('POST', '/api/v1/replica/push', { deviceId: 'dev-1a2b3c', ops: [old] })).json() as Record<string, number>;
    expect(r3).toMatchObject({ accepted: 0, stale: 1 });

    const st = (await call('GET', '/api/v1/replica/status')).json() as { tables: Record<string, { count: number }> };
    expect(sameShape(ex('valid-replica-status.response--basic.json'), st)).toEqual([]);
    expect(st.tables['rec']?.count).toBe(1);
    expect(st.tables['chunk']?.count).toBe(1);
    expect(st.tables['audit']?.count).toBe(1);

    const r4 = (await call('POST', '/api/v1/replica/push', { deviceId: 'dev-1a2b3c', ops: [], live: { rec: [], chunk: ['note-1a'] } })).json() as Record<string, number>;
    expect(r4['pruned']).toBe(1);
    const st2 = (await call('GET', '/api/v1/replica/status')).json() as { tables: Record<string, { count: number }> };
    expect(st2.tables['rec']?.count).toBe(0);
  });

  it('副本推送：审计行带正文、delete 带 row 都被拒（400）；每个成员只看得到自己的副本', async () => {
    for (const f of ['invalid-replica-push.request--audit-with-text.json', 'invalid-replica-push.request--delete-with-row.json', 'invalid-replica-push.request--audit-delete.json']) {
      expect((await call('POST', '/api/v1/replica/push', ex(f))).statusCode, f).toBe(400);
    }
    const kid = (await call('GET', '/api/v1/replica/status', undefined, memberToken)).json() as { tables: Record<string, { count: number }> };
    expect(kid.tables['audit']?.count).toBe(0);
    expect((await call('GET', '/api/v1/replica/status', undefined, 'hth_wrong')).statusCode).toBe(401);
  });

  it('备份密钥托管：只有管理员能存取', async () => {
    const key = { alg: 'A256GCM', keyB64: randomBytes(32).toString('base64'), createdAt: new Date().toISOString() };
    expect((await call('PUT', '/api/v1/backup/key', key, memberToken)).statusCode).toBe(403);
    expect((await call('GET', '/api/v1/backup/key', undefined, memberToken)).statusCode).toBe(403);
    expect((await call('PUT', '/api/v1/backup/key', key)).statusCode).toBe(200);
    const got = await call('GET', '/api/v1/backup/key');
    expect(got.statusCode).toBe(200);
    expect(got.json()).toEqual(key);
  });

  it('加密备份：校验值不符拒收；保留最近 7 份；取回最新一份', async () => {
    expect((await call('GET', '/api/v1/backup/blob/latest')).statusCode).toBe(404);
    const blob = (i: number) => {
      const cipher = randomBytes(64 + i);
      return {
        meta: { v: 1, alg: 'A256GCM', ivB64: randomBytes(12).toString('base64'), createdAt: new Date(Date.now() + i * 1000).toISOString(), plainBytes: 100 + i, sha256OfCipher: createHash('sha256').update(cipher).digest('hex'), deviceId: 'dev-1a2b3c' },
        cipherB64: cipher.toString('base64'),
      };
    };
    const bad = blob(0);
    bad.meta.sha256OfCipher = '0'.repeat(64);
    expect((await call('PUT', '/api/v1/backup/blob', bad)).statusCode).toBe(400);
    let last = blob(0);
    for (let i = 1; i <= 9; i++) {
      last = blob(i);
      const r = await call('PUT', '/api/v1/backup/blob', last);
      expect(r.statusCode).toBe(200);
      expect((r.json() as { kept: number }).kept).toBe(Math.min(i, 7));
    }
    const latest = await call('GET', '/api/v1/backup/blob/latest');
    expect(latest.statusCode).toBe(200);
    const body = latest.json() as { meta: Record<string, unknown>; cipherB64: string };
    expect(sameShape(ex('valid-backup-blob.response--basic.json'), body)).toEqual([]);
    expect(body.cipherB64).toBe(last.cipherB64);
    expect(body.meta['sha256OfCipher']).toBe(last.meta.sha256OfCipher);
    // 别人的备份看不到
    expect((await call('GET', '/api/v1/backup/blob/latest', undefined, memberToken)).statusCode).toBe(404);
  });
});
