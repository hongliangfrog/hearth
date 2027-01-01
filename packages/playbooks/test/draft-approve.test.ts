/**
 * 剧本草稿批准落地（R05 W3.5，需求 8.5）：批准才会写文件，而且只写进指定目录。
 *
 * 每个用例各建一个 `mkdtempSync` 临时目录和自己的内存库——互不影响，也不碰仓库里的
 * config/playbooks。
 */
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { PlaybookRegistry, PlaybookService, adaptPlaybooks } from '../src/index.js';
import type { PlaybookServicesWire } from '../src/index.js';

const SECRET = 'test-secret-test-secret-test-secret-00';

const GOOD_YAML = `id: draft_utility
title: 交电费
kinds:
  - utility
keywords:
  - 电费
needs: []
steps:
  - id: s1
    title: 查一下户号
    kind: auto
  - id: s2
    title: 主人自己付款
    kind: handoff
    hint: 在电网 App 里付款
version: 1
`;

/** 把硬限制动作写成 auto 步骤：schema 必须拒绝，于是永远落不了地。 */
const BAD_AUTO_STEP = GOOD_YAML.replace(
  'title: 查一下户号\n    kind: auto',
  'title: 直接付款\n    kind: auto',
);

/** id 想越出目录：schema 的 `^[a-z][a-z0-9_]{1,40}$` 先挡住。 */
const TRAVERSAL = GOOD_YAML.replace('id: draft_utility', 'id: ../evil');

const cleanup: string[] = [];
afterEach(() => {
  for (const d of cleanup.splice(0)) rmSync(d, { recursive: true, force: true });
});

function setup(): { svc: PlaybookServicesWire; store: Store; scope: Scope; dir: string } {
  const dir = mkdtempSync(join(tmpdir(), 'hearth-draft-'));
  cleanup.push(dir);
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const registry = new PlaybookRegistry(dir);
  registry.load();
  const service = new PlaybookService({ store, registry });
  return { svc: adaptPlaybooks({ service, registry, store, draftDir: dir }), store, scope, dir };
}

/** 同一 household + kind 只允许一条待批草稿（v18 唯一索引），所以每个用例用不同 kind。 */
function propose(store: Store, scope: Scope, kind: string, yaml: string): string {
  const d = store.playbooks.proposeDraft(scope.householdId, kind, yaml);
  expect(d).toBeDefined();
  return d!.id;
}

/**
 * 真·别家的 scope。P0 是单家庭部署：households.ensure() 无论传什么 name 都返回同
 * 一户人家，靠它造不出“第二户”，只能直接往表里塞。
 */
function foreignScope(store: Store): Scope {
  const now = new Date().toISOString();
  const householdId = 'hh_foreign0000000000';
  const memberId = 'mbr_foreign0000000000';
  store.db
    .prepare('INSERT INTO household (id, name, timezone, created_at) VALUES (?, ?, ?, ?)')
    .run(householdId, '别家', 'Asia/Shanghai', now);
  store.db
    .prepare('INSERT INTO member (id, household_id, name, role, created_at) VALUES (?, ?, ?, ?, ?)')
    .run(memberId, householdId, '别家的人', 'admin', now);
  return { householdId, memberId };
}

describe('批准剧本草稿', () => {
  it('批准 → 写文件、状态变 approved、剧本立刻可加载', () => {
    const { svc, store, scope, dir } = setup();
    const id = propose(store, scope, 'utility', GOOD_YAML);

    expect(svc.decideDraft(scope, id, true)).toEqual({ ok: true, file: 'draft_utility.yaml' });
    expect(readFileSync(join(dir, 'draft_utility.yaml'), 'utf8')).toBe(GOOD_YAML);
    expect(store.playbooks.draft(id)!.status).toBe('approved');
    // decideDraft 里重新 load 过 registry，不必等目录监听的 1 秒防抖
    expect(svc.list().some((p) => p.id === 'draft_utility')).toBe(true);
  });

  it('拒绝 → 只改状态，目录里不许多出文件', () => {
    const { svc, store, scope, dir } = setup();
    const id = propose(store, scope, 'parcel', GOOD_YAML);

    expect(svc.decideDraft(scope, id, false)).toEqual({ ok: true });
    expect(store.playbooks.draft(id)!.status).toBe('rejected');
    expect(readdirSync(dir)).toHaveLength(0);
  });

  it('硬限制动作写成 auto：拒绝落地，一个字节都不写，草稿仍是待批', () => {
    const { svc, store, scope, dir } = setup();
    const id = propose(store, scope, 'bill', BAD_AUTO_STEP);

    const r = svc.decideDraft(scope, id, true);
    expect(r.ok).toBe(false);
    expect(r.error).toContain('付款');
    expect(readdirSync(dir)).toHaveLength(0);
    expect(store.playbooks.draft(id)!.status).toBe('proposed');
  });

  it('id 想穿越目录（../evil）：schema 挡住，目录内外都不产生文件', () => {
    const { svc, store, scope, dir } = setup();
    const id = propose(store, scope, 'evil', TRAVERSAL);

    expect(svc.decideDraft(scope, id, true).ok).toBe(false);
    expect(readdirSync(dir)).toHaveLength(0);
    expect(existsSync(join(dir, '..', 'evil.yaml'))).toBe(false);
  });

  it('已有同名剧本且内容不同：不覆盖，如实说要手工合并', () => {
    const { svc, store, scope, dir } = setup();
    writeFileSync(
      join(dir, 'draft_utility.yaml'),
      'id: draft_utility\ntitle: 别人手改过的\n',
      'utf8',
    );
    const id = propose(store, scope, 'gas', GOOD_YAML);

    const r = svc.decideDraft(scope, id, true);
    expect(r.ok).toBe(false);
    expect(r.error).toContain('手工合并');
    expect(readFileSync(join(dir, 'draft_utility.yaml'), 'utf8')).toContain('别人手改过的');
    expect(store.playbooks.draft(id)!.status).toBe('proposed');
  });

  it('内容完全相同的重放：幂等成功', () => {
    const { svc, store, scope, dir } = setup();
    writeFileSync(join(dir, 'draft_utility.yaml'), GOOD_YAML, 'utf8');
    const id = propose(store, scope, 'water', GOOD_YAML);

    expect(svc.decideDraft(scope, id, true).ok).toBe(true);
    expect(readFileSync(join(dir, 'draft_utility.yaml'), 'utf8')).toBe(GOOD_YAML);
  });

  it('已处理过的草稿不能再批', () => {
    const { svc, store, scope } = setup();
    const id = propose(store, scope, 'electric', GOOD_YAML);
    expect(svc.decideDraft(scope, id, true).ok).toBe(true);
    expect(svc.decideDraft(scope, id, true)).toEqual({ ok: false, error: '没有这份待批草稿' });
  });

  it('别的路径进来的 id（不存在 / 别家草稿）都不能写文件', () => {
    const { svc, store, scope, dir } = setup();
    expect(svc.decideDraft(scope, 'pbd_' + '0'.repeat(32), true).ok).toBe(false);

    // 另一户人家的草稿，用本家庭的 scope 去批：按家庭筛草稿，找不到
    const foreignId = propose(store, foreignScope(store), 'foreign', GOOD_YAML);
    expect(svc.decideDraft(scope, foreignId, true).ok).toBe(false);
    // 草稿本身还在，状态没被外人改掉，也没有任何文件产生
    expect(store.playbooks.draft(foreignId)!.status).toBe('proposed');
    expect(readdirSync(dir)).toHaveLength(0);
  });

  it('pendingDrafts 只报能解析出步骤的草稿', () => {
    const { svc, store, scope } = setup();
    propose(store, scope, 'good', GOOD_YAML);
    propose(store, scope, 'broken', 'id: 不是合法剧本\n');

    const list = svc.pendingDrafts(scope.householdId);
    expect(list).toHaveLength(1);
    expect(list[0]!.kind).toBe('good');
    expect(list[0]!.steps).toBe(2);
  });
});
