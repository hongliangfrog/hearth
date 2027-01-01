import { describe, expect, it } from 'vitest';
import { buildExtractPrompt, parseSmartFields } from '../src/index.js';

const TZ = 'Asia/Shanghai';

describe('模型兜底抽取：解析', () => {
  it('解析标准 JSON，本地时间按家庭时区换算', () => {
    const f = parseSmartFields(
      '{"kind":"bill","title":"交研学费","dueAt":"2026-10-02 09:00","amount":380,"who":"儿子","place":null,"note":"微信群接龙"}',
      TZ,
    );
    expect(f).toEqual({
      kind: 'bill',
      title: '交研学费',
      dueAt: '2026-10-02T01:00:00.000Z',
      amount: 380,
      who: '儿子',
      place: null,
      note: '微信群接龙',
    });
  });

  it('容忍 ```json 包裹与前后说明文字', () => {
    const f = parseSmartFields(
      '好的：\n```json\n{"kind":"event","title":"开家长会","dueAt":null}\n```',
      TZ,
    );
    expect(f).toMatchObject({ kind: 'event', title: '开家长会', dueAt: null, amount: null });
  });

  it('字符串金额与 "null" 字符串', () => {
    const f = parseSmartFields('{"kind":"todo","title":"买牛奶","amount":"12.5","who":"null"}', TZ);
    expect(f).toMatchObject({ amount: 12.5, who: null });
  });

  it('不合格的输出返回 undefined', () => {
    expect(parseSmartFields('不知道', TZ)).toBeUndefined();
    expect(parseSmartFields('{"kind":"weird","title":"x"}', TZ)).toBeUndefined();
    expect(parseSmartFields('{"kind":"todo","title":""}', TZ)).toBeUndefined();
    expect(parseSmartFields('{bad json}', TZ)).toBeUndefined();
  });

  it('无法解析的时间置空，不影响其余字段', () => {
    const f = parseSmartFields('{"kind":"todo","title":"体检","dueAt":"下周某天"}', TZ);
    expect(f).toMatchObject({ title: '体检', dueAt: null });
  });

  it('提示包含私有标记、当前时间与原文', () => {
    const p = buildExtractPrompt('周五前交研学费380', '2026-09-29 21:00 （周二）');
    expect(p.startsWith('[hearth:private]')).toBe(true);
    expect(p).toContain('2026-09-29 21:00');
    expect(p).toContain('周五前交研学费380');
  });
});
