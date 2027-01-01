import { createHash } from 'node:crypto';
import type { SubjectKind, SubjectRef } from '@hearth/core';
import type { StoredAdvice } from '@hearth/store';
import type { Scope } from '@hearth/store';
import type { AppContext } from '../context.js';

/**
 * 对象解析与指纹（R06 M7，SPEC §13.5）。把「挂在哪个对象上」的建议统一解析成一份
 * ResolvedSubject：标题给界面、text 给专业预选与提示词、fingerprint 用来判断"情况有变"。
 * 读取一律走 scope 过滤的 repo 方法，对象不存在或不属于本主人 → undefined（上层 404）。
 */
export interface ResolvedSubject {
  kind: SubjectKind;
  id: string;
  title: string;
  text: string;
  fingerprint: string;
  updatedAt: string | null;
}

const sha1 = (s: string): string => createHash('sha1').update(s).digest('hex');

/** 指纹 = 输入数组 JSON 的 sha1 前 16 位（顺序稳定，null 也参与，保证改任一字段就变）。 */
const fingerprintOf = (inputs: Array<string | number | null | undefined>): string =>
  sha1(JSON.stringify(inputs)).slice(0, 16);

/** 若干片段拼成给预选/提示用的文本：过滤空值、每项一行。 */
const joinLines = (parts: Array<string | null | undefined>): string =>
  parts
    .map((p) => (p ?? '').trim())
    .filter((p) => p !== '')
    .join('\n');

/** topic 的稳定 subjectId：不读库，用标题本身派生（同标题 → 同一条 advice）。 */
export const topicSubjectId = (title: string): string => `topic:${sha1(title.trim()).slice(0, 16)}`;

/** 按类型读对象；对象不存在或不属于本人 → undefined。 */
export function resolveSubject(
  ctx: AppContext,
  scope: Scope,
  ref: SubjectRef,
): ResolvedSubject | undefined {
  const store = ctx.store;
  switch (ref.kind) {
    case 'matter': {
      if (!ref.id) return undefined;
      const m = store.matters.get(scope, ref.id);
      if (!m) return undefined;
      return {
        kind: 'matter',
        id: m.id,
        title: m.title,
        text: joinLines([
          m.title,
          m.detail,
          m.nextAction,
          m.waitingOn,
          m.deadlineAt ?? m.dueAt ? `截止：${m.deadlineAt ?? m.dueAt}` : '',
        ]),
        fingerprint: fingerprintOf([m.title, m.detail, m.dueAt, m.deadlineAt, m.status, m.phase]),
        updatedAt: m.updatedAt,
      };
    }
    case 'plan': {
      if (!ref.id) return undefined;
      const p = store.plans.get(scope, ref.id);
      if (!p) return undefined;
      const done = p.milestones.filter((mt) => mt.done).length;
      return {
        kind: 'plan',
        id: p.id,
        title: p.title,
        text: joinLines([p.title, p.why, ...p.milestones.map((mt) => mt.title)]),
        fingerprint: fingerprintOf([p.title, p.why, p.status, p.milestones.length, done]),
        updatedAt: p.updatedAt,
      };
    }
    case 'reminder': {
      if (!ref.id) return undefined;
      const r = store.reminders.get(scope, ref.id);
      if (!r) return undefined;
      return {
        kind: 'reminder',
        id: r.id,
        title: r.title,
        text: joinLines([r.title, r.note, r.dueAt ? `时间：${r.dueAt}` : '']),
        fingerprint: fingerprintOf([r.title, r.note, r.dueAt, r.repeat]),
        updatedAt: r.updatedAt,
      };
    }
    case 'goal': {
      // 目标在配置宪章里（非库表），只读标题与层级；不属于本人 scope 的过滤不适用。
      if (!ref.id) return undefined;
      const g = ctx.butler.goals.get(ref.id);
      if (!g) return undefined;
      return {
        kind: 'goal',
        id: g.id,
        title: g.title,
        text: joinLines([g.title, g.why]),
        fingerprint: fingerprintOf([g.title, g.tier]),
        updatedAt: null,
      };
    }
    case 'calendar': {
      if (!ref.id) return undefined;
      const now = Date.now();
      const from = new Date(now - 30 * 86_400_000);
      const to = new Date(now + 180 * 86_400_000);
      const ev = store.calendar.list(scope, from, to).find((e) => e.eventId === ref.id);
      if (!ev) return undefined;
      return {
        kind: 'calendar',
        id: ev.eventId,
        title: ev.title,
        text: joinLines([ev.title, ev.location, `开始：${ev.startAt}`]),
        fingerprint: fingerprintOf([ev.title, ev.startAt, ev.endAt, ev.location]),
        updatedAt: null,
      };
    }
    case 'card': {
      if (!ref.id) return undefined;
      const c = store.cards.get(scope, ref.id);
      if (!c) return undefined;
      return {
        kind: 'card',
        id: c.id,
        title: c.headline,
        text: joinLines([c.headline, c.detail]),
        fingerprint: fingerprintOf([c.headline, c.detail]),
        updatedAt: c.createdAt,
      };
    }
    case 'topic': {
      const title = (ref.title ?? '').trim();
      if (title.length < 2) return undefined;
      return {
        kind: 'topic',
        id: topicSubjectId(title),
        title,
        text: title,
        fingerprint: fingerprintOf([title]),
        updatedAt: null,
      };
    }
    default:
      return undefined;
  }
}

/** 情况有变 = 指纹不同，或距上次更新超 7 天。 */
export function isStale(advice: StoredAdvice, resolved: ResolvedSubject, now: Date): boolean {
  if (advice.fingerprint !== resolved.fingerprint) return true;
  const then = new Date(advice.updatedAt).getTime();
  if (Number.isNaN(then)) return true;
  return now.getTime() - then > 7 * 86_400_000;
}
