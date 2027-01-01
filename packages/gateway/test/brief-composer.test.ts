/**
 * R06 M4 简报编排离线自证（SPEC §10.5）：tick 到点建一次、同时段判重、runNow 立即排一次。
 * 真机手动触发要 boot 运行时 + 联网 + 花模型费（越界），这里用真实内存库把
 * 「同一天同一时段只建一个 brief 后台任务」这条核心逻辑当场钉死。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import type { AppContext } from '../src/context.js';
import type { Scope } from '@hearth/store';
import { BriefComposer } from '../src/cards/composer.js';

const SECRET = 'test-secret-test-secret-00-test-secret';
const TZ = 'Asia/Shanghai';
const logger = createLogger({ level: 'silent' });

function setup(slots: Array<{ hour: number; minute: number }>) {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({ name: 'h', timezone: TZ, ownerName: 'o' });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const ctx = { store, taskEngine: () => 'dsh', logger } as unknown as AppContext;
  const composer = new BriefComposer({ ctx, slots, timezone: TZ });
  const briefCount = () => (store.tasks.existsSince(scope, 'brief', new Date(0)) ? 1 : 0);
  return { scope, composer, store, briefCount };
}

describe('BriefComposer 每日简报编排', () => {
  it('到点建一个 brief 后台任务，同时段再来一次判重不建', () => {
    const { scope, composer } = setup([{ hour: 7, minute: 30 }]);
    const inWindow = new Date('2026-10-11T07:35:00+08:00');
    expect(composer.tick([scope], inWindow)).toBe(1);
    // 同一时段已有任务 → 不再建（判重靠 created_at >= 本时段起点）
    expect(composer.tick([scope], new Date('2026-10-11T08:00:00+08:00'))).toBe(0);
  });

  it('未到点、也没进宽限窗口时不建', () => {
    const { scope, composer } = setup([{ hour: 7, minute: 30 }]);
    expect(composer.tick([scope], new Date('2026-10-11T06:50:00+08:00'))).toBe(0);
    expect(composer.tick([scope], new Date('2026-10-11T12:00:00+08:00'))).toBe(0);
  });

  it('两位成员各自排一次，互不顶掉', () => {
    const { composer, store } = setup([{ hour: 7, minute: 30 }]);
    const { household, owner } = store.households.ensure({ name: 'h', timezone: TZ, ownerName: 'o' });
    const other = store.members.add(household.id, { name: '家人B', role: 'adult' });
    const a: Scope = { householdId: household.id, memberId: owner.id };
    const b: Scope = { householdId: household.id, memberId: other.id };
    const n = composer.tick([a, b], new Date('2026-10-11T07:40:00+08:00'));
    expect(n).toBe(2);
  });

  it('runNow 立即排一次并返回任务 id（CLI 手动触发路径）', () => {
    const { scope, composer, store } = setup([{ hour: 7, minute: 30 }]);
    const id = composer.runNow(scope);
    expect(id).toMatch(/^tsk_/);
    expect(store.tasks.existsSince(scope, 'brief', new Date(0))).toBe(true);
    expect(store.tasks.get(scope, id)?.kind).toBe('brief');
  });
});
