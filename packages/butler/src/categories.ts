/**
 * 商户 → 消费类别（规则）。按关键词匹配，取第一个命中的类别。
 * 用于自动记账与月度汇总；未命中的归为“其他”，用户可以在对话里纠正。
 */
const RULES: Array<[string, RegExp]> = [
  [
    '餐饮',
    /(美团外卖|饿了么|外卖|餐|饭|面|咖啡|星巴克|瑞幸|麦当劳|肯德基|茶|奶茶|喜茶|蜜雪|烧烤|火锅)/,
  ],
  ['交通', /(滴滴|出行|打车|地铁|公交|加油|中石化|中石油|停车|高速|ETC|铁路|12306|航空|机票)/],
  ['购物', /(淘宝|天猫|京东|拼多多|抖音|唯品会|商城|超市|便利店|盒马|山姆|沃尔玛|永辉)/],
  ['居家', /(物业|水费|电费|燃气|宽带|电信|移动|联通|话费|自来水|供电|国家电网)/],
  ['医疗', /(医院|药店|药房|诊所|体检|大药房)/],
  ['教育', /(学校|培训|教育|课程|书店|学费)/],
  ['娱乐', /(电影|影城|游戏|视频|会员|音乐|爱奇艺|腾讯视频|优酷|网易云|B站|哔哩)/],
  ['转账', /(转账|红包|微信转账|支付宝转账)/],
];

export function categorize(merchant: string | undefined, text: string): string {
  const haystack = `${merchant ?? ''} ${text}`;
  for (const [category, re] of RULES) if (re.test(haystack)) return category;
  return '其他';
}

/** 被识别为订阅 / 自动续费的扣款，用于月度汇报中提示“这些是否还在用”。 */
export function isSubscription(merchant: string | undefined, text: string): boolean {
  return /(自动续费|连续包月|会员自动|续费成功|订阅)/.test(`${merchant ?? ''} ${text}`);
}
