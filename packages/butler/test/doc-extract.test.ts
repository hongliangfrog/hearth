/**
 * 文档转写抽取（R05 W4.1，需求 9.1、9.2、9.3）。
 *
 * 每种类型至少两条样例 + 反例；重点盯三条红线：
 * 证件号不能出现在摘要里、合同不给法律判断、处方不给医疗判断。
 */
import { describe, expect, it } from 'vitest';
import {
  classifyDoc,
  clauseCount,
  extractDoc,
  idKindOf,
  maskSecrets,
  medicineCount,
} from '../src/index.js';

const TODAY = '2026-10-01';

describe('classifyDoc：关键词打分', () => {
  it('账单 / 缴费通知', () => {
    expect(classifyDoc('【国家电网】户号 110101199003074518 的电费账单已出，本期应缴 ￥236.50 元')).toBe('bill');
    expect(classifyDoc('物业费缴纳通知：请于 10月31日 前缴清，逾期收取滞纳金')).toBe('bill');
  });

  it('收据 / 发票 / 支付成功', () => {
    expect(classifyDoc('电子发票（普通发票） 开票日期：2026-09-28 销售方：北京某某科技有限公司')).toBe('receipt');
    expect(classifyDoc('支付成功 ￥58.00 商户：全家便利店')).toBe('receipt');
  });

  it('合同：有甲乙双方或条款编号', () => {
    expect(classifyDoc('甲方：北京星辰科技有限公司 乙方：上海月半工作室 第一条 合作内容')).toBe('contract');
    expect(classifyDoc('房屋租赁合同：出租方与承租方约定……')).toBe('contract');
  });

  it('处方', () => {
    expect(classifyDoc('临床诊断：急性上呼吸道感染。药品：阿莫西林胶囊 口服 每日三次')).toBe('prescription');
    expect(classifyDoc('Rp：头孢克肟片 100mg×12片，用法用量：口服')).toBe('prescription');
  });

  it('证件（比合同、账单更具体，优先胜出）', () => {
    expect(classifyDoc('中华人民共和国居民身份证 公民身份号码 110101199003074518')).toBe('id_card');
    expect(classifyDoc('中华人民共和国护照 持有人 李雷 有效期至 2032年6月18日')).toBe('id_card');
  });

  it('学校通知', () => {
    expect(classifyDoc('致家长的一封信：请一年级3班家长于 10月20日 前完成校服费用缴纳')).toBe('school_notice');
    expect(classifyDoc('【XX小学】明天下午两点家长会，请携带学生手册')).toBe('school_notice');
  });

  it('反例：日常口语不算任何文件', () => {
    expect(classifyDoc('最近嗓子不舒服，想去医院看看')).toBe('other');
    expect(classifyDoc('这单东西我先退了，还没付款')).toBe('other');
    expect(classifyDoc('我的会员证丢了')).toBe('other');
    expect(classifyDoc('')).toBe('other');
  });
});

describe('maskSecrets：完整号码只留末 4 位', () => {
  it('18 位身份证号与 19 位卡号打码', () => {
    expect(maskSecrets('公民身份号码 110101199003074518')).toBe('公民身份号码 ****4518');
    expect(maskSecrets('卡号 6222021234567890123')).toBe('卡号 ****0123');
  });

  it('分组书写的卡号也打码', () => {
    expect(maskSecrets('6222 0212 3456 7890')).toBe('****7890');
  });

  it('日期、手机号不误伤', () => {
    expect(maskSecrets('2026-10-05 前联系 13800138000')).toBe('2026-10-05 前联系 13800138000');
  });
});

describe('结构计数：合同条款、处方药味', () => {
  it('第X条计数', () => {
    expect(clauseCount('第一条 合作内容\n第二条 保密义务\n第三条 违约责任')).toBe(3);
    expect(clauseCount('没有编号的一段话')).toBe(0);
  });

  it('按药剂行计数', () => {
    expect(medicineCount('药品：阿莫西林胶囊\n药品：布洛芬缓释胶囊')).toBe(2);
  });

  it('证件类型', () => {
    expect(idKindOf('中华人民共和国 居民身份证')).toBe('居民身份证');
    expect(idKindOf('社会保障卡 卡号 1234')).toBe('社会保障卡');
    expect(idKindOf('中华人民共和国护照')).toBe('护照');
    expect(idKindOf('随便一张纸')).toBe('证件');
  });
});

describe('extractDoc：账单与凭据', () => {
  it('电费账单：金额、截止、收款方都对上，户号不进摘要', () => {
    const d = extractDoc(
      '【国家电网】户号 110101199003074518 的电费账单已出，本期应缴 ￥236.50 元，请在 10月15日 前缴清，逾期将收取滞纳金。',
      TODAY,
    );
    expect(d.type).toBe('bill');
    expect(d.sensitive).toBe(false);
    expect(d.amount).toBe(236.5);
    expect(d.dueDate).toBe('2026-10-15');
    expect(d.deadline?.kind).toBe('fee');
    expect(d.deadline?.what).toBe('水电燃气费');
    expect(d.title).toBe('国家电网账单');
    expect(d.counterparty).toBe('国家电网');
    expect(d.summary).toContain('2026-10-15 前缴清');
    expect(d.summary).not.toContain('110101199003074518');
  });

  it('物业费：年月日写法也能解析', () => {
    const d = extractDoc('物业费缴纳通知：2026年10月31日前缴清本年度物业费 ¥1280.00 元，逾期收取滞纳金。', TODAY);
    expect(d.type).toBe('bill');
    expect(d.amount).toBe(1280);
    expect(d.dueDate).toBe('2026-10-31');
  });

  it('反例：已经缴过就不再产生截止', () => {
    const d = extractDoc('本月物业费已缴，缴费成功时间 2026年9月30日，金额 ¥1280.00 元。', TODAY);
    expect(d.type).toBe('bill');
    expect(d.dueDate).toBeUndefined();
    expect(d.deadline).toBeUndefined();
  });

  it('收据只留档：销售方与金额，不编造日期', () => {
    const d = extractDoc(
      '电子发票（普通发票） 开票日期：2026-09-28 销售方：北京某某科技有限公司 ¥860.00元 税额 ¥48.76',
      TODAY,
    );
    expect(d.type).toBe('receipt');
    expect(d.amount).toBe(860);
    expect(d.counterparty).toBe('北京某某科技有限公司');
    expect(d.dueDate).toBeUndefined();
    expect(d.summary).toContain('只是留档');
  });

  it('商户支付凭证', () => {
    const d = extractDoc('支付成功 ￥58.00 商户：全家便利店 订单号 20260928112233', TODAY);
    expect(d.type).toBe('receipt');
    expect(d.counterparty).toBe('全家便利店');
    expect(d.amount).toBe(58);
  });
});

describe('extractDoc：合同与处方只报结构', () => {
  const RENTAL = `房屋租赁合同
甲方（出租方）：张三 乙方（承租方）：李四
第一条 租期自 2026-11-01 起至 2027-10-31 止，月租金 ¥3500.00 元。
第二条 违约责任：逾期支付租金的，按日千分之五支付违约金。
第三条 争议解决：协商不成的，向房屋所在地人民法院起诉。`;

  it('合同：sensitive，条款只给数量', () => {
    const d = extractDoc(RENTAL, TODAY);
    expect(d.type).toBe('contract');
    expect(d.sensitive).toBe(true);
    expect(d.summary).toContain('3 条条款');
    expect(d.summary).toContain('不做法律判断');
    // 条款原文不进摘要
    expect(d.summary).not.toContain('违约金');
    expect(d.summary).not.toContain('起诉');
    expect(d.amount).toBe(3500);
    expect(d.dueDate).toBeUndefined();
    expect(d.title).toContain('合同');
  });

  it('合同：甲方冒号后的公司名进 counterparty，有效期进 dueDate', () => {
    const d = extractDoc(
      '合作协议\n甲方：北京星辰科技有限公司\n乙方：上海月半工作室\n合作有效期至 2027-10-31\n第一条 合作范围\n第二条 保密',
      TODAY,
    );
    expect(d.type).toBe('contract');
    expect(d.counterparty).toBe('北京星辰科技有限公司');
    expect(d.dueDate).toBe('2027-10-31');
    expect(d.summary).toContain('2 条条款');
  });

  it('处方：sensitive，只说有几种药，不列药名、不给用药建议', () => {
    const d = extractDoc(
      `门诊处方
临床诊断：急性上呼吸道感染
药品：阿莫西林胶囊 0.5g×24粒 口服 每日三次 每次两粒
药品：布洛芬缓释胶囊 0.3g×20粒 口服 每日两次
医师：王医生 日期：2026-10-05`,
      TODAY,
    );
    expect(d.type).toBe('prescription');
    expect(d.sensitive).toBe(true);
    expect(d.summary).toContain('2 种药品');
    expect(d.summary).toContain('不做医疗判断');
    expect(d.summary).not.toContain('阿莫西林');
    expect(d.summary).not.toContain('每日三次');
    expect(d.dueDate).toBeUndefined();
  });

  it('处方反例：只想去医院看看不算处方', () => {
    const d = extractDoc('最近嗓子不舒服，想去医院看看，不知道要不要挂号。', TODAY);
    expect(d.type).toBe('other');
    expect(d.sensitive).toBe(false);
  });
});

describe('extractDoc：证件', () => {
  it('居民身份证：只留证件类型与有效期，号码不落摘要', () => {
    const d = extractDoc(
      `中华人民共和国居民身份证
公民身份号码 110101199003074518
签发机关 北京市公安局海淀分局
有效期限 2020.10.05-2040.10.05`,
      TODAY,
    );
    expect(d.type).toBe('id_card');
    expect(d.sensitive).toBe(true);
    expect(d.summary).toContain('居民身份证');
    expect(d.summary).toContain('2040-10-05');
    expect(d.summary).not.toContain('110101199003074518');
    expect(d.summary).toContain('证件号码没有保存');
    expect(d.title).toBe('居民身份证到期跟进');
    expect(d.amount).toBeUndefined();
  });

  it('护照：有效期至 2032年6月18日', () => {
    const d = extractDoc('中华人民共和国护照\n持有人 李雷 签发地点 上海\n有效期至 2032年6月18日\n护照号 E12345678', TODAY);
    expect(d.type).toBe('id_card');
    expect(d.dueDate).toBe('2032-06-18');
    expect(d.summary).toContain('护照');
    expect(d.summary).not.toContain('E12345678');
  });

  it('反例：会员证不算证件', () => {
    const d = extractDoc('我的会员证丢了，里面还有积分，怎么办。', TODAY);
    expect(d.type).toBe('other');
    expect(d.sensitive).toBe(false);
  });
});

describe('extractDoc：学校通知与兜底', () => {
  it('致家长的一封信：截止日与「学校费用」', () => {
    const d = extractDoc(
      `致家长的一封信
请一年级3班家长于 10月20日 前完成校服费用缴纳，每人 ¥320.00
本周五下午三点开家长会`,
      TODAY,
    );
    expect(d.type).toBe('school_notice');
    expect(d.sensitive).toBe(false);
    expect(d.dueDate).toBe('2026-10-20');
    expect(d.deadline?.what).toBe('学校费用');
    // 通知类不抽金额（那是账单的事），摘要里保留原文第一句
    expect(d.amount).toBeUndefined();
    expect(d.summary).toContain('学校通知');
    expect(d.title).toBe('学校通知');
  });

  it('家长会通知：学校名进标题，没有事项词就不编截止日', () => {
    const d = extractDoc('【XX小学】明天下午两点家长会，请携带学生手册。缴费单见附件，截止 10月28日。', TODAY);
    expect(d.type).toBe('school_notice');
    expect(d.counterparty).toBe('XX小学');
    expect(d.title).toBe('XX小学的学校通知');
    expect(d.dueDate).toBeUndefined();
  });

  it('认不出来的文字：other，摘要不超 200 字', () => {
    const d = extractDoc(`随便一段很长的话。${'今天事情很多，要记得买菜和拿快递。'.repeat(20)}`, TODAY);
    expect(d.type).toBe('other');
    expect(d.sensitive).toBe(false);
    expect(d.summary.length).toBeLessThanOrEqual(200);
    expect(d.title.length).toBeLessThanOrEqual(60);
  });

  it('空文字也不崩', () => {
    const d = extractDoc('   ', TODAY);
    expect(d.type).toBe('other');
    expect(d.summary.length).toBeGreaterThan(0);
  });
});
