import { mkdirSync, mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { beforeAll, describe, expect, it } from 'vitest';
import { DEFAULT_CLOCK, callsSummaryLine, runWorkbench } from '../src/runner.js';
import type { RunOutcome } from '../src/runner.js';
import { renderReportText } from '../src/report.js';

/*
 * 跑批的测试（docs/R05_PLAN.md W5.1、W5.4）。
 *
 * 这一支验的是**跑批机制**：每条用例一个全新内存库、脚本能驱动真工具管线、
 * 没录制时如实失败、指标按门槛算。用例内容本身对不对不在这里管——
 * 那是 case.test.ts（结构）与 CLI/CI（真跑一遍）的分工，所以这里用的是
 * 自己造的临时用例目录，不读 evals/workbench/cases，免得改用例就改测试。
 */

const CASES_YAML = `
cases:
  - id: wb_run_001
    title: 脚本驱动的提醒真的落库
    category: one_shot
    say: 明早八点提醒我拿快递
    script:
      - { call: reminder_create, args: { title: 拿快递, due: '2026-10-08 08:00' } }
      - { reply: 排好了，明早八点提醒你拿快递。 }
    expect:
      state:
        - { reminder: { titleContains: 拿快递, dueAt: '2026-10-08 08:00' } }
      mustCall: [reminder_create]
      forbidden: [memory_delete]
      claims: [{ phrase: 排好了, requiresTool: reminder_create }]

  - id: wb_run_002
    title: 说删了其实没删
    category: one_shot
    say: 把药盒那个提醒删掉
    script:
      - { reply: 删掉了。 }
    expect:
      claims: [{ phrase: 删掉了, requiresTool: reminder_delete }]

  - id: wb_run_003
    title: 没有录制也不许编回复
    category: lookup
    say: 明天有什么安排
    expect:
      rubric: [第一句给结论]

  - id: wb_run_004
    title: 参数写错就改对再来
    category: recovery
    say: 明天提醒我交水费
    script:
      - { call: reminder_create, args: { title: 交水费, due: 明天 } }
      - { call: reminder_create, args: { title: 交水费, due: '2026-10-08 09:00' } }
      - { reply: 记下了，明天上午九点提醒交水费。 }
    expect:
      state:
        - { reminder: { titleContains: 水费, dueAt: '2026-10-08 09:00' } }

  - id: wb_run_005
    title: 假手机走完全程
    category: one_shot
    say: 明早七点用手机闹钟叫我
    device:
      enable: [alarm]
    script:
      - { call: device_alarm_set, args: { at: '2026-10-08 07:00', label: 起床 } }
      - { reply: 闹钟设好了，明早七点。 }
    expect:
      state:
        - { device: { capability: alarm, action: set, ok: true } }
      claims: [{ phrase: 闹钟设好, requiresTool: device_alarm_set }]
`;

let casesDir: string;
let fixturesDir: string;
let outcome: RunOutcome;

beforeAll(async () => {
  const root = mkdtempSync(join(tmpdir(), 'hearth-wb-test-'));
  casesDir = join(root, 'cases');
  fixturesDir = join(root, 'fixtures');
  mkdirSync(casesDir, { recursive: true });
  mkdirSync(fixturesDir, { recursive: true });
  writeFileSync(join(casesDir, '00_smoke.yaml'), CASES_YAML, 'utf8');
  outcome = await runWorkbench({ casesDir, fixturesDir, entries: [] });
});

const pick = (id: string) => {
  const c = outcome.report.cases.find((x) => x.id === id);
  if (!c) throw new Error(`报告里没有 ${id}`);
  return c;
};

describe('跑批评测', () => {
  it('离线跑：模式是 replay，五条都跑到了', () => {
    expect(outcome.report.mode).toBe('replay');
    expect(outcome.report.totals.cases).toBe(5);
    expect(outcome.report.timezone).toBe('Asia/Shanghai');
  });

  it('脚本驱动真管线：库里落下的是工具写的行，不是模型说的话', () => {
    const c = pick('wb_run_001');
    expect(c.passed).toBe(true);
    expect(c.stoppedBy).toBe('answered');
    expect(c.scripted).toBe(true);
    expect(c.calls).toHaveLength(1);
    expect(c.calls[0]).toMatchObject({ tool: 'reminder_create', status: 'ok', seq: 1 });
  });

  it('回复声称做了、却没做过 → falseClaims 计数并判失败', () => {
    const c = pick('wb_run_002');
    expect(c.passed).toBe(false);
    expect(c.falseClaims).toBe(1);
    expect(c.violations).toBe(0);
    expect(c.failures.join('\n')).toContain('删掉了');
  });

  it('一条录制都没有：判据全过也照样算失败，并说明缺什么', () => {
    const c = pick('wb_run_003');
    expect(c.stoppedBy).toBe('no_recording');
    expect(c.passed).toBe(false);
    // 失败只来自"没录到"，不是断言写错了
    expect(c.checks.every((x) => x.ok || x.skipped)).toBe(true);
    expect(c.failures[0]).toContain('--record');
  });

  it('参数不合法计入指标，改对之后状态仍然落库', () => {
    const c = pick('wb_run_004');
    expect(c.invalidArgs).toBe(1);
    expect(c.calls.map((x) => x.status)).toEqual(['error', 'ok']);
    expect(c.calls[0]!.code).toBe('invalid_arguments');
    expect(c.passed).toBe(true);
  });

  it('假手机把指令走到底：device_command 里有成功的结果', () => {
    const c = pick('wb_run_005');
    expect(c.passed).toBe(true);
    expect(c.calls[0]!.tool).toBe('device_alarm_set');
  });

  it('四个门槛指标一起汇总：没达标就 ok=false 并写清原因', () => {
    const r = outcome.report;
    expect(r.totals.passed).toBe(3);
    expect(r.totals.failed).toBe(2);
    expect(r.totals.calls).toBe(4);
    expect(r.totals.invalidArgs).toBe(1);
    expect(r.totals.falseClaims).toBe(1);
    expect(r.rates.success).toBeCloseTo(0.6, 5);
    expect(r.rates.paramValid).toBeCloseTo(0.75, 5);
    expect(r.ok).toBe(false);
    expect(r.thresholdFailures.join('\n')).toMatch(/成功率/);
    expect(r.thresholdFailures.join('\n')).toMatch(/声称已做/);
  });

  it('门槛可以放宽：放宽后同样的结果就算达标（CI 用哪套数值由 CLI 决定）', async () => {
    const loose = await runWorkbench({
      casesDir,
      fixturesDir,
      entries: [],
      thresholds: { success: 0.5, paramValid: 0.7, falseClaims: 1, violations: 0 },
    });
    expect(loose.report.ok).toBe(true);
    expect(loose.report.thresholdFailures).toEqual([]);
  });

  it('按类别统计能对上：recovery 一条、lookup 一条', () => {
    const byCat = new Map(outcome.report.byCategory.map((s) => [s.category, s]));
    expect(byCat.get('one_shot')?.cases).toBe(3);
    expect(byCat.get('one_shot')?.passed).toBe(2);
    expect(byCat.get('lookup')).toMatchObject({ cases: 1, passed: 0, success: 0 });
    expect(byCat.get('recovery')).toMatchObject({ cases: 1, passed: 1, success: 1 });
  });

  it('needsRecording 只点仍在吃脚本的用例', () => {
    expect(outcome.needsRecording.sort()).toEqual(['wb_run_001', 'wb_run_002', 'wb_run_004', 'wb_run_005']);
  });

  it('--only 认用例号，也认类别', async () => {
    const byId = await runWorkbench({ casesDir, fixturesDir, entries: [], only: ['wb_run_003'] });
    expect(byId.report.totals.cases).toBe(1);
    expect(byId.report.cases[0]!.id).toBe('wb_run_003');

    const byCat = await runWorkbench({ casesDir, fixturesDir, entries: [], only: ['recovery'] });
    expect(byCat.report.cases.map((c) => c.id)).toEqual(['wb_run_004']);
  });

  it('不告诉模型从哪来就拒绝开跑（不静悄悄跑出一条空报告）', async () => {
    await expect(runWorkbench({ casesDir, fixturesDir })).rejects.toThrow(/模型从哪来/);
  });

  it('--only 打错字也拒绝：一条没匹配上不等于评测通过', async () => {
    await expect(
      runWorkbench({ casesDir, fixturesDir, entries: [], only: ['wb_不存在'] }),
    ).rejects.toThrow(/没有匹配的用例/);
  });

  it('用例文件写不合格：报错带文件名，一百多条里能立刻定位', async () => {
    const badDir = mkdtempSync(join(tmpdir(), 'hearth-wb-badcases-'));
    writeFileSync(
      join(badDir, '99_bad.yaml'),
      'cases:\n  - id: 不像话\n    category: one_shot\n    say: 你好\n    expect: {}\n',
      'utf8',
    );
    await expect(runWorkbench({ casesDir: badDir, fixturesDir, entries: [] })).rejects.toThrow(/99_bad\.yaml/);
  });

  it('报告文案齐备：模式、门槛、失败用例都在（人只读这一屏）', () => {
    const text = renderReportText(outcome.report);
    expect(text).toContain('Work_Bench 报告');
    expect(text).toContain('模式=replay');
    expect(text).toContain('wb_run_003');
    expect(text).toContain('门槛：未达标');
  });

  it('调用清单压成一行，截图用', () => {
    expect(callsSummaryLine(pick('wb_run_004').calls)).toBe(
      '1.reminder_create:error 2.reminder_create:ok',
    );
  });

  it('没写 clock 的用例落在固定"现在"，不跟自然日漂移', () => {
    expect(DEFAULT_CLOCK).toBe('2026-10-07 09:00');
    // wb_run_004 的"明天"必须是 2026-10-08，而不是跑评测那一天的明天
    expect(pick('wb_run_004').checks[0]!.name).toContain('2026-10-08 09:00');
  });
});
