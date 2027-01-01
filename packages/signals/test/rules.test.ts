import { describe, expect, it } from 'vitest';
import { extract, isOtp, resolveDate } from '../src/rules.js';

const ctx = { today: '2026-09-28' };

/*
 * 样本来自常见短信 / 通知格式（已替换为虚构的号码、金额、地址）。
 * 这组用例同时是抽取评测集的起点（docs/NEXT_ITERATION.md 4.2）。
 */

describe('验证码', () => {
  it.each([
    '【招商银行】您的验证码为 482913，5分钟内有效，请勿泄露',
    '【淘宝】动态码 123456，用于登录，请勿告诉他人',
    'Your verification code is 889900',
  ])('%s', (text) => {
    expect(isOtp(text)).toBe(true);
    expect(extract(text, ctx).kind).toBe('otp');
  });
});

describe('快递', () => {
  it('驿站取件码', () => {
    const r = extract(
      '【菜鸟驿站】您的中通包裹已到达幸福里小区菜鸟驿站，请凭取件码3-2-1045及时取件，营业时间 08:00-21:00',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'parcel',
      fields: { state: 'arrived', code: '3-2-1045', carrier: '中通' },
    });
    expect(r.kind === 'parcel' && r.fields.station).toContain('驿站');
  });

  it('快递柜取件码', () => {
    const r = extract(
      '【丰巢】您的顺丰快递已存入丰巢柜（阳光花园3号门），取件码 88321456，请24小时内取件',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'parcel',
      fields: { state: 'arrived', code: '88321456', carrier: '顺丰' },
    });
  });

  it('派送中', () => {
    const r = extract(
      '【京东】您的订单正在派送中，快递员张师傅 138****0000 将为您送达，请保持电话畅通',
      ctx,
    );
    expect(r).toMatchObject({ kind: 'parcel', fields: { state: 'delivering', carrier: '京东' } });
  });

  it('已签收', () => {
    const r = extract('【韵达快递】您的快件 YD4312345678901 已签收，感谢使用韵达', ctx);
    expect(r).toMatchObject({
      kind: 'parcel',
      fields: { state: 'signed', tracking: 'YD4312345678901' },
    });
  });
});

describe('账单', () => {
  it('信用卡账单', () => {
    const r = extract(
      '【招商银行】您尾号1234的信用卡本期账单金额人民币3,286.50元，最低还款328.65元，还款日10月8日',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'bill',
      fields: { issuer: '招商银行', amount: 3286.5, dueDate: '2026-10-08', cardTail: '1234' },
    });
  });

  it('跨年的还款日', () => {
    const r = extract('【建设银行】您的信用卡本期应还款 1200.00 元，到期还款日 1月5日', {
      today: '2026-12-20',
    });
    expect(r).toMatchObject({ kind: 'bill', fields: { amount: 1200, dueDate: '2027-01-05' } });
  });

  it('还款成功不是待办账单', () => {
    expect(extract('【招商银行】您尾号1234的信用卡还款成功，金额3,286.50元', ctx).kind).toBe(
      'payment',
    );
  });
});

describe('动账', () => {
  it('消费', () => {
    const r = extract(
      '【工商银行】您尾号5678卡9月28日12:30在美团外卖消费人民币45.80元，余额12,345.67元',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'payment',
      fields: { direction: 'out', amount: 45.8, cardTail: '5678', balance: 12345.67 },
    });
    expect(r.kind === 'payment' && r.fields.merchant).toContain('美团');
  });

  it('入账', () => {
    const r = extract(
      '【建设银行】您尾号0001的账户9月28日工资收入人民币15,000.00元，余额20,000.00元',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'payment',
      fields: { direction: 'in', amount: 15000, cardTail: '0001' },
    });
  });

  it('没有金额不算动账', () => {
    expect(extract('【工商银行】尊敬的客户，您的账户已开通消费提醒服务', ctx).kind).toBe('other');
  });
});

describe('行程', () => {
  it('12306 火车票', () => {
    const r = extract(
      '【铁路客服】订单E123456789，张三您已购10月8日G1234次北京南08:10开，7车12F号，检票口：B12',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'trip',
      fields: {
        mode: 'train',
        number: 'G1234',
        departAt: '2026-10-08 08:10',
        seat: '7车12F号',
        gate: 'B12',
      },
    });
  });

  it('航班', () => {
    const r = extract(
      '【国航】您预订的 10月15日 CA1234 航班 北京—上海 14:30 起飞，请提前办理值机',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'trip',
      fields: { mode: 'flight', number: 'CA1234', departAt: '2026-10-15 14:30' },
    });
  });
});

describe('预约', () => {
  it('医院挂号', () => {
    const r = extract(
      '【市儿童医院】您已预约成功：儿科 10月3日 上午 就诊，请携带身份证与医保卡',
      ctx,
    );
    expect(r).toMatchObject({
      kind: 'appointment',
      fields: { org: '市儿童医院', dept: '儿科', at: '2026-10-03 09:00' },
    });
  });
});

describe('其他', () => {
  it.each(['【美团】周末狂欢，外卖满30减15', '今晚吃什么？', '【中国移动】您本月流量已使用80%'])(
    '%s',
    (text) => {
      expect(extract(text, ctx).kind).toBe('other');
    },
  );
});

describe('resolveDate', () => {
  it('补全年份', () => {
    expect(resolveDate('10月8日', '2026-09-28')).toBe('2026-10-08');
    expect(resolveDate('12月25日', '2027-01-10')).toBe('2026-12-25');
    expect(resolveDate('2027年3月1日', '2026-09-28')).toBe('2027-03-01');
  });
});
