/** 多图多模态管线（需求 24；Property 15、16）。 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { createStore, openDatabase } from '@hearth/store';
import { MediaPipeline, parseAnalysis, scrubSecrets } from '../src/media.js';

function setup() {
  const db = openDatabase(':memory:');
  const store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({ name: 'h', timezone: 'Asia/Shanghai', ownerName: 'o' });
  return { db, store, scope: { householdId: household.id, memberId: owner.id } };
}

const img = (n: number, ocr?: string) => ({ data: `${'A'.repeat(200)}${n}`, mimeType: 'image/png' as const, ocrText: ocr });

describe('scrubSecrets', () => {
  it('身份证、银行卡、验证码打码（Property 16 兜底）', () => {
    const s = scrubSecrets('身份证 110101199001011234，卡号 6222020200001234567，验证码 123456');
    expect(s).not.toContain('110101199001011234');
    expect(s).not.toContain('6222020200001234567');
    expect(s).not.toContain('123456');
  });
});

describe('MediaPipeline', () => {
  it('单图失败不影响其他；每张图都有终态；分析结果落库（Property 15）', async () => {
    const { store, scope } = setup();
    let acted = '';
    const p = new MediaPipeline({
      store,
      logger: createLogger({ level: 'silent' }),
      vision: async (_s, image) => {
        if (image.data.endsWith('2')) throw new Error('模型超时');
        return `订单\n商品：儿童雨靴 ¥129\n要点：10月25日前可退货`;
      },
      think: async () =>
        JSON.stringify({
          summary: '两张是同一个订单，雨靴 10 月 25 日前可退。',
          items: [{ idx: 0, kind: '订单', facts: ['雨靴 ¥129'] }, { idx: 9, kind: '越界', facts: [] }],
          todos: [{ title: '决定雨靴退不退', due: '2026-10-25 20:00', amount: 129 }],
          memories: [],
          insights: [],
          questions: [],
        }),
      act: async (_s, _b, a) => {
        acted = a.todos[0]!.title;
        return '已交给管家';
      },
    });
    const batch = store.media.createBatch(scope, { source: 'share', items: [1, 2, 3].map((n) => ({ sha256: String(n), mime: 'image/png' })) });
    const done = await p.process(scope, batch.id, [img(1), img(2), img(3)]);
    expect(done?.status).toBe('partial');
    expect(done?.items.map((i) => i.status)).toEqual(['done', 'failed', 'done']);
    expect(done?.summary).toContain('雨靴');
    expect(acted).toBe('决定雨靴退不退');
    expect(store.media.search(scope, '雨靴').length).toBeGreaterThan(0);
  });

  it('没有视觉模型时用手机 OCR 文字', async () => {
    const { store, scope } = setup();
    const p = new MediaPipeline({ store, logger: createLogger({ level: 'silent' }) });
    const batch = store.media.createBatch(scope, { source: 'share', items: [{ sha256: '1', mime: 'image/png', ocrText: '物业费 ¥320 10月底前' }] });
    const done = await p.process(scope, batch.id, [img(1, '物业费 ¥320 10月底前')]);
    expect(done?.status).toBe('done');
    expect(done?.summary).toContain('未使用视觉模型');
  });

  it('全部失败', async () => {
    const { store, scope } = setup();
    const p = new MediaPipeline({ store, logger: createLogger({ level: 'silent' }), vision: async () => '' });
    const batch = store.media.createBatch(scope, { source: 'share', items: [{ sha256: '1', mime: 'image/png' }] });
    expect((await p.process(scope, batch.id, [img(1)]))?.status).toBe('failed');
  });

  it('E2b-05：结构化抽取成功时写 image_type/extract_json/summary（管线接入，不是只转写）', async () => {
    const { db, store, scope } = setup();
    const bill =
      '{"type":"bill","summary":"电费账单 128.50 元","confidence":0.9,' +
      '"fields":{"issuer":"国家电网","amount":128.5,"dueDate":"2026-10-25","accountTail":"9012"}}';
    const p = new MediaPipeline({
      store,
      logger: createLogger({ level: 'silent' }),
      vision: async () => bill,
    });
    const batch = store.media.createBatch(scope, { source: 'share', items: [{ sha256: 'b1', mime: 'image/png' }] });
    const done = await p.process(scope, batch.id, [img(1, '国家电网 应付 128.50 元 截止 2026-10-25')]);
    expect(done?.items[0]?.status).toBe('done');
    // MediaItem 接口不带新列（避免旧客户端语义变化），所以直接查库断言
    const row = db
      .prepare<unknown[], { image_type: string; extract_json: string; summary: string }>(
        'SELECT image_type, extract_json, summary FROM media_item WHERE batch_id = ?',
      )
      .get(batch.id);
    expect(row?.image_type).toBe('bill');
    expect(row?.summary).toContain('电费');
    const extract = JSON.parse(row!.extract_json) as Record<string, unknown>;
    expect(extract.amount).toBe(128.5);
    expect(extract.dueDate).toBe('2026-10-25');
    expect(extract.issuer).toBe('国家电网');
  });

  it('E2b-05：抽不出结构（type=other）时退回整段转写，不写结构化列', async () => {
    const { db, store, scope } = setup();
    const p = new MediaPipeline({
      store,
      logger: createLogger({ level: 'silent' }),
      vision: async () => '这是一张风景照，没有任何单据信息',
    });
    const batch = store.media.createBatch(scope, { source: 'share', items: [{ sha256: 'b2', mime: 'image/png' }] });
    const done = await p.process(scope, batch.id, [img(1)]);
    expect(done?.items[0]?.status).toBe('done');
    const row = db
      .prepare<unknown[], { image_type: string | null }>('SELECT image_type FROM media_item WHERE batch_id = ?')
      .get(batch.id);
    expect(row?.image_type).toBeNull(); // 降级路径不伪装成结构化结果
  });

  it('分析结果解析：丢弃越界与不合格字段', () => {
    const a = parseAnalysis('前言 {"summary":"s","items":[{"idx":5,"kind":"x"}],"todos":[{"title":""},{"title":"交费","due":"明天"}]}', 2);
    expect(a?.items).toHaveLength(0);
    expect(a?.todos).toEqual([{ title: '交费', due: undefined, amount: undefined, note: undefined }]);
    expect(parseAnalysis('没有 json', 1)).toBeUndefined();
  });
});
