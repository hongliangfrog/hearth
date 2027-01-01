/**
 * 文件归档工具（R05 W4.3，需求 9.1、9.2、9.3、9.6）。
 *
 * 走真实 ToolExecutor + 真实 store：抽取器用假实现（分类本身在
 * `@hearth/butler/test/doc-extract.test.ts` 里逐类型测），这里只盯落地行为：
 * 幂等、不写完整证件号、合同 / 处方不抽条款、剧本联动、写后回读。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { PolicyEngine } from '@hearth/policy';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';
import { TOOLS, ToolExecutor } from '../src/index.js';
import type {
  ButlerToolServices,
  DocFieldsWire,
  DocServices,
  ExecuteOutcome,
  PlaybookServices,
} from '../src/index.js';

const SECRET = 'test-secret-test-secret-0000000000';
const ID_NUMBER = '110101199003074518';

/**
 * ok 结果的落点在 `out.result` 里（RunOutcome = {status:'ok'; result: ToolResult}），
 * 每个用例都先断过 status === 'ok'，这里只做类型疏通。
 */
type OkBody = { text?: string; data?: Record<string, unknown>; card?: Record<string, unknown> };
const okOf = (out: ExecuteOutcome): OkBody =>
  (out as { result?: OkBody }).result ?? (out as unknown as OkBody);
const dataOf = (out: ExecuteOutcome): Record<string, unknown> => okOf(out).data ?? {};
const textOf = (out: ExecuteOutcome): string => okOf(out).text ?? '';
const cardOf = (out: ExecuteOutcome): Record<string, unknown> => okOf(out).card ?? {};

/** 按关键词给出结构化字段：和真抽取器同形状，分类逻辑不在这里重复测。 */
function docFor(text: string): DocFieldsWire {
  if (/身份证|护照/.test(text))
    return {
      type: 'id_card',
      title: '居民身份证到期跟进',
      dueDate: '2040-10-05',
      summary: '已识别证件：居民身份证，有效期至 2040-10-05。证件号码没有保存。',
      sensitive: true,
    };
  if (/合同/.test(text))
    return {
      type: 'contract',
      title: '合同（3条）',
      amount: 3500,
      summary:
        '这是一份合同，识别到 3 条条款。条款内容请你自己看原件确认——Hearth 不做法律判断，也不会替你签署。',
      sensitive: true,
    };
  if (/处方/.test(text))
    return {
      type: 'prescription',
      title: '处方',
      summary:
        '这是一张处方，识别到 2 种药品。用药请遵医嘱或问药师——Hearth 不做医疗判断，也不会替你决定吃不吃。',
      sensitive: true,
    };
  if (/发票|收据|支付成功/.test(text))
    return {
      type: 'receipt',
      title: '全家便利店付款凭证',
      amount: 58,
      counterparty: '全家便利店',
      summary: '付款凭证：全家便利店，金额 ¥58。这是一张已完成的凭据，只是留档，不需要再做什么。',
      sensitive: false,
    };
  if (/家长/.test(text))
    return {
      type: 'school_notice',
      title: '学校通知',
      dueDate: '2026-10-20',
      deadline: { kind: 'fee', what: '学校费用', date: '2026-10-20' },
      summary: '学校通知：2026-10-20 前要办。致家长的一封信',
      sensitive: false,
    };
  return {
    type: 'bill',
    title: '国家电网账单',
    amount: 236.5,
    dueDate: '2026-10-15',
    counterparty: '国家电网',
    deadline: { kind: 'fee', what: '水电燃气费', date: '2026-10-15', amount: 236.5 },
    summary: '账单：国家电网，应缴 ¥236.5，2026-10-15 前缴清。截止事项：水电燃气费。',
    sensitive: false,
  };
}

const countRows = (store: Store, table: string): number =>
  store.db.prepare<[], { n: number }>(`SELECT COUNT(*) AS n FROM ${table}`).get()!.n;

function setup() {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const scope: Scope = { householdId: household.id, memberId: owner.id };
  const seen: string[] = [];
  const changed: string[] = [];
  const butler: ButlerToolServices = {
    briefing: () => ({ headline: '', items: [], spending: null, yesterday: null }),
    focusGoals: () => [],
    goals: () => [],
    onMatterChanged: (_scope, matter) => changed.push(matter.id),
  };
  const docs: DocServices = {
    extract: (text) => {
      seen.push(text);
      return docFor(text);
    },
    mask: (text) => text.replace(/\d{13,19}[Xx]?/g, '****4518'),
    wrapExternal: (t) => `〈资料〉${t}〈/资料〉`,
  };
  const exec = new ToolExecutor(TOOLS, {
    store,
    policy: new PolicyEngine(() => ({ paused: false })),
    logger: createLogger({ level: 'silent' }),
    timezone: 'Asia/Shanghai',
  });
  exec.setButler(butler);
  exec.setServices({ docs });
  const caller = () => ({
    householdId: household.id,
    memberId: owner.id,
    engineId: 'native',
    origin: 'user' as const,
  });
  return { store, scope, exec, caller, seen, changed, countRows };
}

describe('doc_ingest：未接线与参数', () => {
  it('没有注入抽取器时如实报 not_available', async () => {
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
    const out = await exec.execute(
      'doc_ingest',
      { text: '电费账单，10月15日前缴清' },
      { householdId: household.id, memberId: owner.id, engineId: 'native', origin: 'user' },
    );
    expect(out.status).toBe('error');
    if (out.status === 'error') expect(out.code).toBe('not_available');
    expect(countRows(store, 'matter')).toBe(0);
  });

  it('text 与 mediaBatchId 都没给 → 参数错误，不落任何东西', async () => {
    const { exec, caller, store } = setup();
    const out = await exec.execute('doc_ingest', {}, caller());
    expect(out.status).toBe('error');
    if (out.status === 'error') expect(out.code).toBe('invalid_arguments');
    expect(countRows(store, 'matter')).toBe(0);
    expect(countRows(store, 'memory')).toBe(0);
  });
});

describe('doc_ingest：账单与凭据落事务', () => {
  it('账单：建事务、写硬截止、回读通过、管家被通知', async () => {
    const { exec, caller, store, scope, changed } = setup();
    const out = await exec.execute(
      'doc_ingest',
      {
        text: `【国家电网】户号 ${ID_NUMBER} 的电费账单已出，本期应缴 ￥236.50 元，请在 10月15日 前缴清。`,
        source: '拍照',
      },
      caller(),
    );
    expect(out.status).toBe('ok');
    const data = dataOf(out);
    expect(data['kind']).toBe('matter');
    expect(data['docType']).toBe('bill');
    expect(data['created']).toBe(true);
    const id = data['matterId'] as string;
    const matter = store.matters.get(scope, id)!;
    expect(matter.kind).toBe('bill');
    expect(matter.title).toBe('国家电网账单');
    expect(matter.source).toBe('document');
    expect(matter.dedupeKey).toMatch(/^doc:bill:[0-9a-f]{16}$/);
    expect(matter.dueAt?.startsWith('2026-10-15')).toBe(true);
    expect(matter.deadlineAt).toBe(matter.dueAt);
    expect(matter.fields['docType']).toBe('bill');
    expect(matter.fields['counterparty']).toBe('国家电网');
    expect(matter.fields['source']).toBe('拍照');
    // 原文（含户号）不进字段
    expect(JSON.stringify(matter.fields)).not.toContain(ID_NUMBER);
    expect(changed).toEqual([id]);

    const audited = store.db
      .prepare<
        [string],
        { action: string; decision: string }
      >('SELECT action, decision FROM audit WHERE action = ?')
      .all('tool.doc_ingest');
    expect(audited.map((r) => r.decision)).toContain('ok');
    expect(audited.map((r) => r.decision)).not.toContain('verify_failed');
  });

  it('返回文本里：原文摘录被包裹，且号码已被隐去', async () => {
    const { exec, caller } = setup();
    const out = await exec.execute(
      'doc_ingest',
      { text: `户号 ${ID_NUMBER} 的电费账单，本期应缴 ￥236.50 元，10月15日前缴清` },
      caller(),
    );
    const text = textOf(out);
    expect(text).toContain('〈资料〉');
    expect(text).toContain('****4518');
    expect(text).not.toContain(ID_NUMBER);
  });

  it('幂等：同一张图重复上传只留一件事，第二次如实说已在跟进', async () => {
    const { exec, caller, store } = setup();
    const text = '【国家电网】电费账单已出，本期应缴 ￥236.50 元，请在 10月15日 前缴清。';
    const first = await exec.execute('doc_ingest', { text }, caller());
    const second = await exec.execute('doc_ingest', { text: `${text}  ` }, caller());
    expect(dataOf(first)['created']).toBe(true);
    expect(dataOf(second)['created']).toBe(false);
    expect(dataOf(second)['matterId']).toBe(dataOf(first)['matterId']);
    expect(countRows(store, 'matter')).toBe(1);
    expect(textOf(second)).toContain('已经在跟进');
  });

  it('收据留档：不带截止时间', async () => {
    const { exec, caller, store, scope } = setup();
    const out = await exec.execute(
      'doc_ingest',
      { text: '支付成功 ￥58.00 商户：全家便利店' },
      caller(),
    );
    const matter = store.matters.get(scope, dataOf(out)['matterId'] as string)!;
    expect(matter.kind).toBe('bill');
    expect(matter.dueAt).toBeNull();
    expect(matter.deadlineAt).toBeNull();
    expect(textOf(out)).toContain('只是留档');
  });

  it('学校通知：待办 + 截止', async () => {
    const { exec, caller, store, scope } = setup();
    const out = await exec.execute(
      'doc_ingest',
      { text: '致家长的一封信：请一年级3班家长于 10月20日 前完成校服费用缴纳' },
      caller(),
    );
    const matter = store.matters.get(scope, dataOf(out)['matterId'] as string)!;
    expect(matter.kind).toBe('todo');
    expect(matter.dueAt?.startsWith('2026-10-20')).toBe(true);
  });
});

describe('doc_ingest：敏感件不越界', () => {
  it('证件只写一条记忆，内容里没有证件号，也不建事务', async () => {
    const { exec, caller, store, scope, changed } = setup();
    const out = await exec.execute(
      'doc_ingest',
      { text: `中华人民共和国居民身份证 公民身份号码 ${ID_NUMBER} 有效期限 2020.10.05-2040.10.05` },
      caller(),
    );
    expect(out.status).toBe('ok');
    const data = dataOf(out);
    expect(data['kind']).toBe('memory');
    expect(data['sensitive']).toBe(true);
    const memory = store.memories.get(scope, data['memoryId'] as string)!;
    expect(memory.content).toContain('居民身份证');
    expect(memory.content).not.toContain(ID_NUMBER);
    expect(memory.visibility).toBe('private');
    expect(countRows(store, 'matter')).toBe(0);
    expect(changed).toHaveLength(0);
    expect(textOf(out)).toContain('证件号没有保存');
    expect(cardOf(out)['kind']).toBe('memory');

    // 同一张证件再来一次（文字只差空白）：不重复记
    const again = await exec.execute(
      'doc_ingest',
      {
        text: `中华人民共和国居民身份证 公民身份号码 ${ID_NUMBER}  有效期限 2020.10.05-2040.10.05`,
      },
      caller(),
    );
    expect(textOf(again)).toContain('已经记过');
    expect(countRows(store, 'memory')).toBe(1);
  });

  it('合同：只登记不转述条款，明细等于结构摘要', async () => {
    const { exec, caller, store, scope } = setup();
    const clause = '第二条 违约责任：逾期支付租金的，按日千分之五支付违约金。';
    const out = await exec.execute(
      'doc_ingest',
      {
        text: `房屋租赁合同\n第一条 租期自 2026-11-01 起至 2027-10-31 止，月租金 ¥3500.00 元。\n${clause}`,
      },
      caller(),
    );
    const matter = store.matters.get(scope, dataOf(out)['matterId'] as string)!;
    expect(matter.kind).toBe('todo');
    expect(matter.detail).toContain('不做法律判断');
    expect(matter.detail).not.toContain('违约金');
    expect(textOf(out)).toContain('这类文件只登记，不解读');
    expect(cardOf(out)['subtitle']).toBe('请你自己确认');
  });

  it('处方：不列药名、不做医疗判断', async () => {
    const { exec, caller, store, scope } = setup();
    const out = await exec.execute(
      'doc_ingest',
      { text: '门诊处方 药品：阿莫西林胶囊 口服 每日三次 药品：布洛芬缓释胶囊' },
      caller(),
    );
    const matter = store.matters.get(scope, dataOf(out)['matterId'] as string)!;
    expect(matter.kind).toBe('todo');
    expect(matter.detail).toContain('不做医疗判断');
    expect(matter.detail).not.toContain('阿莫西林');
  });
});

describe('doc_ingest：图片批次', () => {
  it('mediaBatchId：逐图转写拼成文字（视觉优先），再按类型落地', async () => {
    const { exec, caller, store, scope, seen } = setup();
    const batch = store.media.createBatch(scope, {
      source: 'camera',
      items: [
        {
          sha256: 'a'.repeat(64),
          mime: 'image/jpeg',
          ocrText: '电费账单，本期应缴 ￥236.50 元，10月15日前缴清',
        },
        { sha256: 'b'.repeat(64), mime: 'image/jpeg', ocrText: '第一版的模糊文字' },
      ],
    });
    store.media.updateItem(batch.items[1]!.id, {
      visionText: '支付成功 ￥58.00 商户：全家便利店',
      status: 'done',
    });

    const out = await exec.execute('doc_ingest', { mediaBatchId: batch.id }, caller());
    expect(out.status).toBe('ok');
    const fed = seen[seen.length - 1]!;
    // 第 2 张取视觉文字（覆盖 OCR），第 1 张沿用 OCR
    expect(fed).toContain('【第1张】电费账单');
    expect(fed).toContain('【第2张】支付成功');
    expect(fed).not.toContain('第一版的模糊文字');
    expect(textOf(out)).toContain('已记下');
  });

  it('批次不存在 / 没有转写文字：如实说，不编造事务', async () => {
    const { exec, caller, store, scope } = setup();
    const missing = await exec.execute(
      'doc_ingest',
      { mediaBatchId: 'mdb_' + '0'.repeat(32) },
      caller(),
    );
    expect(missing.status).toBe('ok'); // 是"没做成"，不是"执行失败"
    expect(textOf(missing)).toContain('没有找到图片批次');
    expect(dataOf(missing)['kind']).toBe('none');

    const empty = store.media.createBatch(scope, {
      source: 'camera',
      items: [{ sha256: 'c'.repeat(64), mime: 'image/png', ocrText: null }],
    });
    const noText = await exec.execute('doc_ingest', { mediaBatchId: empty.id }, caller());
    expect(textOf(noText)).toContain('还没有可用的转写文字');
    expect(countRows(store, 'matter')).toBe(0);
  });

  it('别人的批次读不到（getBatch 按家庭 + 成员过滤）', async () => {
    const { exec, caller, store, scope } = setup();
    // P0 是单家庭部署：households.ensure() 永远返回同一个家庭，造“别家”只能直接写表
    const otherHousehold = 'hh_foreign0000000000';
    const otherMember = 'mbr_foreign0000000000';
    store.db
      .prepare('INSERT INTO household (id, name, timezone, created_at) VALUES (?, ?, ?, ?)')
      .run(otherHousehold, '别家', 'Asia/Shanghai', new Date().toISOString());
    store.db
      .prepare(
        'INSERT INTO member (id, household_id, name, role, created_at) VALUES (?, ?, ?, ?, ?)',
      )
      .run(otherMember, otherHousehold, '别家的人', 'admin', new Date().toISOString());
    const theirBatch = store.media.createBatch(
      { householdId: otherHousehold, memberId: otherMember },
      {
        source: 'camera',
        items: [
          { sha256: 'd'.repeat(64), mime: 'image/jpeg', ocrText: '电费账单，10月15日前缴清' },
        ],
      },
    );
    const out = await exec.execute('doc_ingest', { mediaBatchId: theirBatch.id }, caller());
    expect(textOf(out)).toContain('没有找到图片批次');
    expect(countRows(store, 'matter')).toBe(0);

    // 同家庭、不同成员的批次也一样读不到（getBatch 还比 member_id）
    const sibling = 'mbr_sibling0000000000';
    store.db
      .prepare(
        'INSERT INTO member (id, household_id, name, role, created_at) VALUES (?, ?, ?, ?, ?)',
      )
      .run(sibling, scope.householdId, '家人', 'adult', new Date().toISOString());
    const siblingBatch = store.media.createBatch(
      { householdId: scope.householdId, memberId: sibling },
      {
        source: 'camera',
        items: [
          { sha256: 'e'.repeat(64), mime: 'image/jpeg', ocrText: '电费账单，10月15日前缴清' },
        ],
      },
    );
    const out2 = await exec.execute('doc_ingest', { mediaBatchId: siblingBatch.id }, caller());
    expect(textOf(out2)).toContain('没有找到图片批次');
    expect(countRows(store, 'matter')).toBe(0);
  });
});

describe('doc_ingest：与剧本联动', () => {
  /** 记账用的假剧本服务：只关心 match / start 被怎么调用。 */
  function fakePlaybooks(log: Array<Record<string, unknown>>, failStart = false): PlaybookServices {
    return {
      list: () => [{ id: 'utility_bill', title: '交电费' }],
      match: (input) => {
        log.push({ matched: input.title });
        return /账单|电费/.test(input.title) ? { id: 'utility_bill', title: '交电费' } : undefined;
      },
      start: (_scope, id, o) => {
        log.push({ started: id, matterId: o.matterId, inputs: o.inputs });
        if (failStart) throw new Error('剧本目录里没有这一份');
        return {
          runId: 'pbr_' + '1'.repeat(32),
          created: true,
          action: { type: 'do', text: '先在电网 App 里查户号', stepId: 's1', title: '查户号' },
        };
      },
      answer: () => ({ type: 'done' }),
      stepDone: () => ({ type: 'done' }),
      wait: () => ({ type: 'done' }),
      cancel: () => {},
    };
  }

  it('命中剧本就启动，并把事务与已知信息带过去', async () => {
    const { exec, caller, store, scope } = setup();
    const log: Array<Record<string, unknown>> = [];
    exec.setServices({ playbooks: fakePlaybooks(log) });
    const out = await exec.execute(
      'doc_ingest',
      { text: '电费账单，本期应缴 ￥236.50 元，10月15日前缴清' },
      caller(),
    );
    expect(out.status).toBe('ok');
    const id = dataOf(out)['matterId'] as string;
    const started = log.find((e) => e['started']);
    expect(started).toMatchObject({ started: 'utility_bill', matterId: id });
    expect((started as { inputs?: Record<string, unknown> }).inputs).toMatchObject({
      amount: 236.5,
      dueDate: '2026-10-15',
      counterparty: '国家电网',
    });
    expect(textOf(out)).toContain('交电费');
    expect(store.matters.get(scope, id)!.title).toBe('国家电网账单');
  });

  it('剧本启动失败不影响归档：事务仍在，话里说清楚', async () => {
    const { exec, caller, store, scope } = setup();
    exec.setServices({ playbooks: fakePlaybooks([], true) });
    const out = await exec.execute(
      'doc_ingest',
      { text: '电费账单，10月15日前缴清 ￥236.50 元' },
      caller(),
    );
    expect(out.status).toBe('ok');
    expect(store.matters.get(scope, dataOf(out)['matterId'] as string)).toBeDefined();
    expect(textOf(out)).toContain('没能启动');
  });

  it('证件类不进剧本', async () => {
    const { exec, caller } = setup();
    const log: Array<Record<string, unknown>> = [];
    exec.setServices({ playbooks: fakePlaybooks(log) });
    const out = await exec.execute(
      'doc_ingest',
      { text: `中华人民共和国居民身份证 公民身份号码 ${ID_NUMBER} 有效期至 2040年10月5日` },
      caller(),
    );
    expect(textOf(out)).not.toContain('按它接着办');
    expect(log.some((e) => e['started'])).toBe(false);
  });
});

describe('doc_ingest：风险声明', () => {
  it('本地、可撤销、不对外；描述里写死"不保存完整证件号"和"不代办"', () => {
    const t = TOOLS.find((x) => x.name === 'doc_ingest')!;
    expect(t.domain).toBe('butler');
    expect(t.risk).toBe('write');
    expect(t.external).toBe(false);
    expect(t.reversible).toBe(true);
    expect(t.description).toContain('不保存完整证件号');
    expect(t.description).toContain('不做法律判断');
    expect(t.description).toContain('不做医疗判断');
    expect(t.description).toContain('本工具不会代办');
  });
});
