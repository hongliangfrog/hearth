import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { beforeAll, describe, expect, it } from 'vitest';
import { runWorkbench } from '../src/runner.js';
import type { RunOutcome } from '../src/runner.js';

/*
 * R07 修复自证：workbench 的 cards 服务接线（docs/R07_POLISH_PLAN.md §3.3 cardValid / §4.1 Q4）。
 *
 * 背景：S1 之前 workbench 的 wireServices 只注入了 playbooks/docs/search，没有注入 services.cards，
 * 于是 card_present 在真管线里抛 not_available（"卡片服务未启用"）。离线判分只看递交的卡形状，
 * 掩盖了这个缺口；但在线 --record 时真模型每次调 card_present 都收到"工具执行失败"，
 * 于是反复重试（校准报告里单条用例烧到 12 次调用 / 105 秒），Q4 卡片首过率根本无法真实测量。
 *
 * 这条测试用「脚本驱动真管线」复现该路径：一张形状合法的卡必须落进 CardService 并通过，
 * 工具结果状态回到 ok——这是本次接线唯一有意义的可观测信号。
 */

const CARD_YAML = `
cases:
  - id: wb_card_wire_ok
    title: 合法卡片走真服务落库
    category: brief
    say: 生成今天的早间简报。
    script:
      - call: card_present
        args:
          topic: r07.test.card
          tag: { period: today, label: 今天, icon: clock }
          tone: blue
          headline: 今天有 3 件事要办
          detail: 上午家长会、顺路取快递、给妈妈回电话。
          evidence: [{ label: 提醒与待办清单, ref: { kind: reminder } }]
          actions:
            - label: 查看全部
              style: primary
              do: { kind: open, target: reminder }
      - reply: 已经为你排好今天的卡片。
    expect:
      cards: { min: 1 }

  - id: wb_card_wire_bad
    title: 非法卡片被真服务如实拒收
    category: brief
    say: 生成今天的早间简报。
    script:
      - call: card_present
        args:
          topic: r07.test.bad
          tag: { period: today, label: 今天, icon: clock }
          tone: blue
          headline: 太短
          evidence: [{ label: 提醒, ref: { kind: reminder } }]
      - reply: 刚才那张卡没通过校验。
    expect: {}
`;

let outcome: RunOutcome;

beforeAll(async () => {
  const root = mkdtempSync(join(tmpdir(), 'hearth-wb-cards-'));
  const casesDir = join(root, 'cases');
  const fixturesDir = join(root, 'fixtures');
  mkdirSync(casesDir, { recursive: true });
  mkdirSync(fixturesDir, { recursive: true });
  writeFileSync(join(casesDir, '00_cards.yaml'), CARD_YAML, 'utf8');
  outcome = await runWorkbench({ casesDir, fixturesDir, entries: [] });
});

const pick = (id: string) => {
  const c = outcome.report.cases.find((x) => x.id === id);
  if (!c) throw new Error(`报告里没有 ${id}`);
  return c;
};

describe('workbench cards 服务接线（R07 Q4 可测性修复）', () => {
  it('合法卡片：card_present 走 CardService 返回 ok，不再 not_available', () => {
    const c = pick('wb_card_wire_ok');
    const call = c.calls.find((x) => x.tool === 'card_present');
    expect(call).toBeDefined();
    // 关键回归信号：修复前这里必然是 'error'（卡片服务未启用）
    expect(call!.status).toBe('ok');
    // 真服务过了 cardInputSchema，判分器据此认定首过
    expect(c.checks.find((x) => x.name === '卡片数量')?.ok).toBe(true);
  });

  it('非法卡片（headline 少于 4 字）：真服务如实拒收，不计为成功落库', () => {
    const c = pick('wb_card_wire_bad');
    const call = c.calls.find((x) => x.tool === 'card_present');
    expect(call).toBeDefined();
    // 拒收是真 CardService 的行为（校验不过返回错误给模型，让它改了再调），不是 harness 缺口
    expect(call!.status).not.toBe('ok');
  });
});
