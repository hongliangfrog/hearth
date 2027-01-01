/*
 * 自动记忆提炼（docs/STATUS.md 第 4 章“记性”）：从用户的话里找出值得长期记住的稳定事实，
 * 作为“待确认的 memory_save”交给主人，确认后才写入记忆。
 *
 * 规则优先（快、准、小模型也能跑）；只看用户自己说的话，不看模型回复，避免把模型的猜测当事实。
 * 永远不提炼：验证码、密码、完整证件号、银行卡号（由规则与隐私检测共同把关）。
 */

export interface MemoryCandidate {
  /** 第三人称的一句话，例如“老婆对芒果过敏” */
  content: string;
  tags: string[];
  /** 触发的规则，便于排查和统计有用率 */
  rule: string;
}

interface Rule {
  id: string;
  tag: string;
  pattern: RegExp;
  /** 把匹配结果改写成可以直接保存的一句话；返回 undefined 表示放弃 */
  render: (m: RegExpExecArray) => string | undefined;
}

// 长的称谓放前面：否则“我老婆”会先匹配成“我”
const WHO =
  '(我老婆|我老公|我妈|我爸|老婆|老公|孩子|儿子|女儿|妈妈|爸爸|爷爷|奶奶|外公|外婆|婆婆|公公|岳父|岳母|我)';

/** “我”在记忆里改写为“主人”，其余称谓原样保留（记忆属于这个家）。 */
const person = (w: string) => (w === '我' ? '主人' : w.replace(/^我/, ''));

const RULES: Rule[] = [
  {
    id: 'allergy',
    tag: '健康',
    pattern: new RegExp(`${WHO}(?:对)?([\\u4e00-\\u9fa5A-Za-z]{1,10}?)过敏`),
    render: (m) => `${person(m[1] ?? '')}对${m[2]}过敏`,
  },
  {
    id: 'dislike_food',
    tag: '偏好',
    pattern: new RegExp(`${WHO}(?:不吃|不能吃|忌口)([\\u4e00-\\u9fa5]{1,8})`),
    render: (m) => `${person(m[1] ?? '')}不吃${m[2]}`,
  },
  {
    id: 'like',
    tag: '偏好',
    pattern: new RegExp(`${WHO}(?:最)?(?:喜欢|爱吃|爱喝)([\\u4e00-\\u9fa5A-Za-z]{1,10})`),
    render: (m) => `${person(m[1] ?? '')}喜欢${m[2]}`,
  },
  {
    id: 'birthday',
    tag: '家人',
    pattern: new RegExp(`${WHO}(?:的)?生日(?:是|在)?\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]`),
    render: (m) => `${person(m[1] ?? '')}的生日是${Number(m[2])}月${Number(m[3])}日`,
  },
  {
    id: 'school',
    tag: '孩子',
    pattern:
      /(孩子|儿子|女儿)(?:在)?([\u4e00-\u9fa5]{2,16}(?:小学|中学|幼儿园|学校))(?:上学|读书|念书)?(?:.{0,4}?([一二三四五六初高]{1,2}年级|[一二三]年级|大班|中班|小班))?/,
    render: (m) => `${m[1]}在${m[2]}${m[3] ? `读${m[3]}` : '上学'}`,
  },
  {
    id: 'medication',
    tag: '健康',
    pattern: new RegExp(
      `${WHO}(?:每天|每日|长期)(?:要|都)?吃([\\u4e00-\\u9fa5A-Za-z0-9]{2,12}?)(?:药)?(?:[，。,.]|$)`,
    ),
    render: (m) => `${person(m[1] ?? '')}每天吃${m[2]}`,
  },
  {
    id: 'chronic',
    tag: '健康',
    pattern: new RegExp(`${WHO}(?:有)?(高血压|糖尿病|高血脂|哮喘|痛风|心脏病|甲亢|甲减)`),
    render: (m) => `${person(m[1] ?? '')}有${m[2]}`,
  },
  {
    id: 'car_plate',
    tag: '居家',
    // 车牌：省份简称 + 字母 + 5~6 位
    pattern:
      /(?:车牌|车牌号)(?:是|为)?\s*([京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼][A-Z][A-Z0-9]{5,6})/,
    render: (m) => `家里的车牌号是${m[1]}`,
  },
  {
    id: 'remember',
    tag: '其他',
    // 明确说“记住 / 记一下”的：直接作为候选（管家在对话里可能已经存了，保存时会去重）
    pattern: /(?:帮我)?(?:记住|记一下|记下来)[：:，,\s]*(.{4,80}?)(?:[。！!]|$)/,
    render: (m) => m[1]?.trim(),
  },
];

/** 绝不记的内容：验证码、密码、证件号、银行卡号。 */
const FORBIDDEN = [
  /验证码|校验码|动态码|密码|口令|PIN/i,
  /\d{17}[\dXx]/, // 身份证
  /\d{16,19}/, // 银行卡
];

export function harvestMemories(userText: string): MemoryCandidate[] {
  const text = userText.replace(/\s+/g, ' ').trim();
  if (text.length < 4 || FORBIDDEN.some((re) => re.test(text))) return [];
  const out = new Map<string, MemoryCandidate>();
  for (const r of RULES) {
    const m = r.pattern.exec(text);
    if (!m) continue;
    const content = r.render(m)?.replace(/[，。,.!！]+$/, '');
    if (!content || content.length < 4 || content.length > 80) continue;
    if (FORBIDDEN.some((re) => re.test(content))) continue;
    // “记住”规则与具体规则重叠时，保留更具体的
    if (r.id === 'remember' && out.size > 0) continue;
    out.set(content, { content, tags: [r.tag], rule: r.id });
  }
  return [...out.values()];
}
