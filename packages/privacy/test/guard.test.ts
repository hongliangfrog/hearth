import { describe, expect, it } from 'vitest';
import { PRIVATE_DATA_MARKER, PrivacyGuard, isValidCnId, isValidLuhn } from '../src/index.js';

const lenient = new PrivacyGuard({ defaultUserSensitivity: 'public', systemMessages: 'inspect' });
const strict = new PrivacyGuard({ defaultUserSensitivity: 'private', systemMessages: 'private' });

// 18 位身份证号（校验位正确的测试号码）
const VALID_ID = '11010519491231002X';
// Luhn 校验通过的测试卡号
const VALID_CARD = '6222021234567890128';

describe('校验函数', () => {
  it('身份证校验位', () => {
    expect(isValidCnId(VALID_ID)).toBe(true);
    expect(isValidCnId('110105194912310021')).toBe(false);
    expect(isValidCnId('12345')).toBe(false);
  });

  it('Luhn', () => {
    expect(isValidLuhn(VALID_CARD)).toBe(true);
    expect(isValidLuhn('6222021234567890123')).toBe(false);
  });
});

describe('PrivacyGuard.inspect', () => {
  it('通用问题在宽松模式下为 public', () => {
    const r = lenient.inspect([{ role: 'user', content: '北京明天天气怎么样？' }]);
    expect(r.sensitivity).toBe('public');
  });

  it('默认严格模式：未命中规则的用户消息也按 private 处理', () => {
    const r = strict.inspect([{ role: 'user', content: '北京明天天气怎么样？' }]);
    expect(r.sensitivity).toBe('private');
    expect(r.reasons).toContain('default_user_private');
  });

  it('手机号、邮箱、个人关键词为 private', () => {
    expect(lenient.inspect([{ role: 'user', content: '联系 13812345678' }]).sensitivity).toBe(
      'private',
    );
    expect(lenient.inspect([{ role: 'user', content: '发到 a.b@example.com' }]).sensitivity).toBe(
      'private',
    );
    expect(lenient.inspect([{ role: 'user', content: '我老婆最近血压有点高' }]).sensitivity).toBe(
      'private',
    );
  });

  it('身份证号与银行卡号为 secret；校验位不对的数字串不算', () => {
    expect(lenient.inspect([{ role: 'user', content: `身份证 ${VALID_ID}` }]).sensitivity).toBe(
      'secret',
    );
    expect(lenient.inspect([{ role: 'user', content: `卡号 ${VALID_CARD}` }]).sensitivity).toBe(
      'secret',
    );
    expect(
      lenient.inspect([{ role: 'user', content: '订单号 110105194912310021' }]).sensitivity,
    ).not.toBe('secret');
  });

  it('工具返回结果一律为 private', () => {
    const r = lenient.inspect([
      { role: 'user', content: '天气' },
      { role: 'tool', content: '晴' },
    ]);
    expect(r.sensitivity).toBe('private');
    expect(r.reasons).toContain('tool_result');
  });

  it('Hearth 私有数据标记为 private', () => {
    const r = lenient.inspect([
      { role: 'assistant', content: `${PRIVATE_DATA_MARKER}\n找到 1 条记忆` },
    ]);
    expect(r.sensitivity).toBe('private');
  });

  it('system 消息默认按 private 处理', () => {
    expect(strict.inspect([{ role: 'system', content: '你是助手' }]).sensitivity).toBe('private');
    expect(lenient.inspect([{ role: 'system', content: '你是助手' }]).sensitivity).toBe('public');
  });

  it('多轮中任意一条为 private，整个请求为 private', () => {
    const r = lenient.inspect([
      { role: 'user', content: '我的房贷还剩多少' },
      { role: 'assistant', content: '还剩 30 万' },
      { role: 'user', content: '讲个笑话' },
    ]);
    expect(r.sensitivity).toBe('private');
  });

  it('检查多段内容与 tool_calls 参数', () => {
    const r = lenient.inspect([
      {
        role: 'user',
        content: [
          { type: 'text', text: '看看这个' },
          { type: 'text', text: '13812345678' },
        ],
      },
    ]);
    expect(r.sensitivity).toBe('private');
    const r2 = lenient.inspect([
      {
        role: 'assistant',
        content: null,
        tool_calls: [{ function: { arguments: `{"id":"${VALID_ID}"}` } }],
      },
    ]);
    expect(r2.sensitivity).toBe('secret');
  });

  it('全局正则多次调用结果一致（lastIndex 不残留）', () => {
    for (let i = 0; i < 3; i++) {
      expect(lenient.inspect([{ role: 'user', content: '电话 13812345678' }]).sensitivity).toBe(
        'private',
      );
    }
  });
});

describe('PrivacyGuard.redactSecrets', () => {
  it('打码身份证、银行卡、密码与密钥，不修改原消息', () => {
    const original = [
      {
        role: 'user',
        content: `身份证 ${VALID_ID}，卡号 ${VALID_CARD}，密码：abc12345，key sk-abcdefghijklmnopqrstuvwxyz`,
      },
    ];
    const { messages, redactions } = lenient.redactSecrets(original);
    const text = messages[0]?.content as string;
    expect(redactions).toBeGreaterThanOrEqual(4);
    expect(text).not.toContain(VALID_ID);
    expect(text).not.toContain(VALID_CARD);
    expect(text).not.toContain('abc12345');
    expect(text).not.toContain('sk-abcdefghijklmnopqrstuvwxyz');
    expect(text).toContain('0128'); // 银行卡保留后四位
    expect(original[0]?.content).toContain(VALID_ID);
  });

  it('不打码 private 级内容（手机号保持原样，由路由保证只去本地）', () => {
    const { messages, redactions } = lenient.redactSecrets([
      { role: 'user', content: '电话 13812345678' },
    ]);
    expect(redactions).toBe(0);
    expect(messages[0]?.content).toBe('电话 13812345678');
  });

  it('处理多段内容', () => {
    const { messages } = lenient.redactSecrets([
      { role: 'user', content: [{ type: 'text', text: VALID_ID }] },
    ]);
    const parts = messages[0]?.content as Array<{ text: string }>;
    expect(parts[0]?.text).not.toContain(VALID_ID);
  });
});
