import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import { htmlToText, isPrivateAddress } from '../src/tools/web.js';
import { needsReview } from '../src/index.js';

function setup() {
  const store = createStore(openDatabase(':memory:'), 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  return { store, scope: { householdId: household.id, memberId: owner.id } };
}

describe('计划', () => {
  it('勾完全部里程碑自动完成，只报告新完成的', () => {
    const { store, scope } = setup();
    const p = store.plans.create(scope, {
      title: '今年存下 5 万',
      milestones: [
        { title: '3 月存到 1.2 万', due: '2026-03-31' },
        { title: '6 月存到 2.5 万', due: null },
      ],
      next: '把工资日设成自动转存',
    });
    const r1 = store.plans.update(scope, p.id, { complete: [0], progress: '3 月存到 1.3 万' })!;
    expect(r1.completed.map((m) => m.title)).toEqual(['3 月存到 1.2 万']);
    expect(r1.plan.status).toBe('active');
    expect(r1.plan.progress.at(-1)?.note).toBe('3 月存到 1.3 万');
    const r2 = store.plans.update(scope, p.id, { complete: [0, 1] })!;
    expect(r2.completed.map((m) => m.title)).toEqual(['6 月存到 2.5 万']);
    expect(r2.plan.status).toBe('done');
  });

  it('只能看到自己的计划', () => {
    const { store, scope } = setup();
    const p = store.plans.create(scope, {
      title: 'x 计划',
      milestones: [{ title: 'a1', due: null }],
    });
    const other = store.members.add(scope.householdId, { name: '老婆', role: 'adult' });
    expect(
      store.plans.get({ householdId: scope.householdId, memberId: other.id }, p.id),
    ).toBeUndefined();
  });
});

describe('守门员：哪些操作要复核', () => {
  const tool = (
    over: Partial<{ name: string; risk: 'read' | 'write'; external: boolean; reversible: boolean }>,
  ) => ({
    name: 'reminder_create',
    risk: 'write' as const,
    external: false,
    reversible: true,
    ...over,
  });
  it('主人直接发起的不复核', () => {
    expect(needsReview(tool({ external: true }), { origin: 'user' })).toBe(false);
  });
  it('自主发起：影响他人、不可撤销、手机动作要复核；普通可撤销写入不复核', () => {
    expect(needsReview(tool({ external: true }), { origin: 'untrusted_content' })).toBe(true);
    expect(needsReview(tool({ reversible: false }), { origin: 'untrusted_content' })).toBe(true);
    expect(
      needsReview(tool({ name: 'device_calendar_add_event' }), { origin: 'untrusted_content' }),
    ).toBe(true);
    expect(needsReview(tool({}), { origin: 'untrusted_content' })).toBe(false);
    expect(
      needsReview(tool({ risk: 'read', external: true }), { origin: 'untrusted_content' }),
    ).toBe(false);
  });
});

describe('网页查询', () => {
  it('拒绝内网、回环、Tailscale 地址', () => {
    for (const ip of [
      '127.0.0.1',
      '10.1.2.3',
      '192.168.1.20',
      '172.20.0.1',
      '169.254.1.1',
      '100.100.1.1',
      '::1',
      'fd00::1',
      '::ffff:192.168.1.1',
    ]) {
      expect(isPrivateAddress(ip)).toBe(true);
    }
    for (const ip of ['8.8.8.8', '223.5.5.5', '2400:3200::1'])
      expect(isPrivateAddress(ip)).toBe(false);
  });

  it('网页转纯文本：去脚本和导航，保留段落', () => {
    const { title, text } = htmlToText(
      '<html><head><title>通知 &amp; 公告</title><script>alert(1)</script></head><body><nav>首页</nav><p>第一段</p><p>第二段&nbsp;内容</p></body></html>',
    );
    expect(title).toBe('通知 & 公告');
    expect(text).toContain('第一段');
    expect(text).toContain('第二段 内容');
    expect(text).not.toContain('alert');
    expect(text).not.toContain('首页');
  });
});
