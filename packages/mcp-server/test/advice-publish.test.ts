/**
 * advice_publish 工具（R06 M7，SPEC §13.7）。
 *
 * 走真实 ToolExecutor，AdviceService 用假实现（校验/净化/存版本在 gateway 的
 * `advice-flow.test.ts` 里端到端测），这里只盯工具的转发行为：
 * 未注入服务、无 conversationId、校验失败原因透传、成功回版本号。
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import { TOOLS, ToolExecutor } from '../src/index.js';
import type { AgentServices, ExecuteOutcome } from '../src/index.js';

const SECRET = 'test-secret-test-secret-0000000000';

const EXAMPLES = resolve(
  dirname(fileURLToPath(import.meta.url)),
  '../../../contracts/advice/examples',
);
const firstName = readdirSync(EXAMPLES).filter((f) => !f.startsWith('invalid-')).sort()[0];
const VALID = JSON.parse(readFileSync(resolve(EXAMPLES, firstName), 'utf8')) as unknown;

const textOf = (out: ExecuteOutcome): string => {
  const body = (out as { result?: { text?: string } }).result;
  return body?.text ?? '';
};

type PublishCall = {
  scope: { householdId: string; memberId: string };
  conversationId: string;
  raw: unknown;
  engineId: string | null;
};

function makeExec(
  advice?: AgentServices['advice'],
): { exec: ToolExecutor; householdId: string; memberId: string } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const exec = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
  });
  if (advice) exec.setServices({ advice });
  return { exec, householdId: household.id, memberId: owner.id };
}

describe('advice_publish', () => {
  it('没有注入建议服务时如实回「未启用」，不报错', async () => {
    const { exec, householdId, memberId } = makeExec();
    const out = await exec.execute(
      'advice_publish',
      { advice: VALID },
      { householdId, memberId, engineId: 'butler', origin: 'user', conversationId: 'cnv_1' },
    );
    expect(out.status).toBe('ok');
    expect(textOf(out)).toBe('专家建议服务未启用。');
  });

  it('没有 conversationId 时不发布', async () => {
    let called = false;
    const advice: NonNullable<AgentServices['advice']> = {
      publish: () => {
        called = true;
        return { ok: true, version: 1 };
      },
    };
    const { exec, householdId, memberId } = makeExec(advice);
    const out = await exec.execute(
      'advice_publish',
      { advice: VALID },
      { householdId, memberId, engineId: 'butler', origin: 'user' },
    );
    expect(out.status).toBe('ok');
    expect(textOf(out)).toBe('没有会话信息，不能发布建议。');
    expect(called).toBe(false);
  });

  it('服务返回校验失败时把中文原因原样透传给模型', async () => {
    const advice: NonNullable<AgentServices['advice']> = {
      publish: () => ({ ok: false, error: '第 1 个视角第 1 条太空泛：注意安全，请改成具体做法' }),
    };
    const { exec, householdId, memberId } = makeExec(advice);
    const out = await exec.execute(
      'advice_publish',
      { advice: VALID },
      { householdId, memberId, engineId: 'butler', origin: 'user', conversationId: 'cnv_2' },
    );
    expect(out.status).toBe('ok');
    expect(textOf(out)).toContain('没有发布：');
    expect(textOf(out)).toContain('太空泛');
  });

  it('发布成功回版本号，并带上正确的 scope / conversationId / raw / engineId', async () => {
    let seen: PublishCall | undefined;
    const advice: NonNullable<AgentServices['advice']> = {
      publish: (scope, conversationId, raw, engineId) => {
        seen = { scope, conversationId, raw, engineId };
        return { ok: true, version: 3 };
      },
    };
    const { exec, householdId, memberId } = makeExec(advice);
    const out = await exec.execute(
      'advice_publish',
      { advice: VALID },
      { householdId, memberId, engineId: 'dsh', origin: 'user', conversationId: 'cnv_9' },
    );
    expect(out.status).toBe('ok');
    expect(textOf(out)).toBe('已发布第 3 版建议。');
    expect(seen?.scope).toEqual({ householdId, memberId });
    expect(seen?.conversationId).toBe('cnv_9');
    expect(seen?.engineId).toBe('dsh');
    expect(seen?.raw).toEqual(VALID);
  });

  it('缺 advice 参数 → 参数校验错误，不进服务', async () => {
    let called = false;
    const advice: NonNullable<AgentServices['advice']> = {
      publish: () => {
        called = true;
        return { ok: true, version: 1 };
      },
    };
    const { exec, householdId, memberId } = makeExec(advice);
    const out = await exec.execute(
      'advice_publish',
      {},
      { householdId, memberId, engineId: 'butler', origin: 'user', conversationId: 'cnv_1' },
    );
    expect(out.status).toBe('error');
    expect(called).toBe(false);
  });
});
