/**
 * 统一看图抽取（E2b-03，设计 §4.3）。覆盖 TODO 要求的四种情况：
 * 正常、schema 校验失败（重试仍失败降级）、OCR 交叉核对不一致、模型报错。
 * 全程用假视觉模型，不联网。
 */
import { describe, expect, it } from 'vitest';
import { createLogger } from '@hearth/core';
import { buildVisionPrompt, extractImage, firstJsonObject, ocrDisagrees } from '../src/vision/extract.js';

const logger = createLogger({ level: 'silent' });
const scope = { householdId: 'h', memberId: 'm' };
const img = (ocr?: string) => ({ data: 'AAAA', mimeType: 'image/png' as const, ocrText: ocr });

const BILL_OK =
  '{"type":"bill","summary":"电费账单 128.50 元","confidence":0.9,"fields":{"issuer":"国家电网","amount":128.5,"dueDate":"2026-10-25","accountTail":"9012"}}';

describe('extractImage 四种情况', () => {
  it('正常：结构化字段落好，金额/日期与 OCR 一致 → 不需核对', async () => {
    const deps = { vision: async () => BILL_OK, logger };
    const ex = await extractImage(deps, scope, img('金额 128.50 截止 2026-10-25'));
    expect(ex?.type).toBe('bill');
    expect(ex?.fields.amount).toBe(128.5);
    expect(ex?.summary).toContain('电费');
    expect(ex?.needsConfirm).toBe(false);
    expect(ex?.confidence).toBe(0.9);
  });

  it('校验失败：两次都不是合法 JSON → 降级为 other，只留摘要，标待核对，且模型被调两次', async () => {
    let calls = 0;
    const deps = {
      vision: async () => {
        calls += 1;
        return '这是一张电费账单，金额一百多块'; // 没有 JSON 对象
      },
      logger,
    };
    const ex = await extractImage(deps, scope, img());
    expect(calls).toBe(2); // 重试一次
    expect(ex?.type).toBe('other');
    expect(ex?.fields).toEqual({});
    expect(ex?.confidence).toBe(0.3);
    expect(ex?.needsConfirm).toBe(true);
  });

  it('校验失败：第一次非 JSON、第二次合法 → 采纳第二次', async () => {
    let calls = 0;
    const deps = {
      vision: async () => {
        calls += 1;
        return calls === 1 ? '先说两句废话' : BILL_OK;
      },
      logger,
    };
    const ex = await extractImage(deps, scope, img('128.50 2026-10-25'));
    expect(calls).toBe(2);
    expect(ex?.type).toBe('bill');
  });

  it('OCR 不一致：金额在 OCR 里找不到 → 置信度压到 0.5、needsConfirm=true', async () => {
    const wrong = BILL_OK.replace('"amount":128.5', '"amount":999'); // 只改 amount 字段，让它与 OCR 对不上
    const deps = { vision: async () => wrong, logger };
    const ex = await extractImage(deps, scope, img('国家电网 应付 128.50 元 截止 2026-10-25'));
    expect(ex?.needsConfirm).toBe(true);
    expect(ex!.confidence).toBeLessThanOrEqual(0.5);
  });

  it('模型报错：抛异常 → 返回 undefined，不写半截结果', async () => {
    const deps = {
      vision: async () => {
        throw new Error('模型 500');
      },
      logger,
    };
    expect(await extractImage(deps, scope, img())).toBeUndefined();
  });

  it('隐私：摘要里夹带完整卡号/验证码会被打码，绝不原样返回', async () => {
    const leak =
      '{"type":"receipt","summary":"卡号 6222020200001234567 验证码 123456","confidence":0.9,"fields":{"merchant":"超市","amount":88,"date":"2026-10-01","category":"食品"}}';
    const deps = { vision: async () => leak, logger };
    const ex = await extractImage(deps, scope, img('6222020200001234567 123456 88 2026-10-01'));
    expect(ex?.summary).not.toContain('6222020200001234567');
    expect(ex?.summary).not.toContain('123456');
  });
});

describe('firstJsonObject', () => {
  it('从带前后缀噪声的文本里取第一个平衡对象', () => {
    expect(firstJsonObject('好的：{"a":1} 就这样')).toEqual({ a: 1 });
  });
  it('嵌套对象与字符串里的花括号不误判', () => {
    expect(firstJsonObject('{"a":{"b":2},"note":"有 } 号"}')).toEqual({ a: { b: 2 }, note: '有 } 号' });
  });
  it('没有对象或解析失败返回 undefined', () => {
    expect(firstJsonObject('全是文字')).toBeUndefined();
    expect(firstJsonObject('{坏 JSON,}')).toBeUndefined();
  });
});

describe('ocrDisagrees', () => {
  it('金额一致 → false', () => {
    expect(ocrDisagrees({ amount: 128.5 }, '应付 128.50')).toBe(false);
  });
  it('金额不一致 → true', () => {
    expect(ocrDisagrees({ amount: 999 }, '应付 128.50')).toBe(true);
  });
  it('日期一致（含中文写法）→ false', () => {
    expect(ocrDisagrees({ dueDate: '2026-10-25' }, '截止 2026年10月25日')).toBe(false);
  });
  it('没有 OCR 文字时不判定', () => {
    expect(ocrDisagrees({ amount: 999 }, undefined)).toBe(false);
    expect(ocrDisagrees({ amount: 999 }, '太短')).toBe(false);
  });
});

describe('buildVisionPrompt', () => {
  it('要求只输出一个 JSON，并声明隐私规则与类型清单', () => {
    const p = buildVisionPrompt('这是保单');
    expect(p).toContain('一个 JSON');
    expect(p).toContain('只写后 4 位');
    expect(p).toContain('bill');
    expect(p).toContain('这是保单');
  });
});
