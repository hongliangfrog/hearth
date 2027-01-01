/**
 * 专家建议协议（R06 M7，对应需求 R6，SPEC §13.2）。**唯一真相源是这份 zod schema**：
 * JSON Schema（contracts/advice/advice.schema.json）由 `scripts/gen-contracts.ts` 从它生成，
 * `contracts/advice/examples/*.json` 是手写样例，core 与 gateway 的单测都对拍它。
 *
 * 设计原则同卡片：引擎只描述"给出什么建议"，不描述"怎么画"；长度是硬约束，超了拒收不截断。
 * `subjectRefSchema` / `SUBJECT_KINDS` 定义在 card.ts（advise 动作的载荷），这里复用，避免 core 内部循环依赖。
 */
import { z } from 'zod';
import { cardActionDoSchema, type SubjectKind } from './card.js';

/**
 * 专业目录（跨学科的"学科池"）。keywords 用于 Hearth 预选；regulated=true 的只给通用信息并自动加免责声明。
 * 新增专业只改这张表。id 一旦发布不改名（§14.23：目录只在 DISCIPLINES，提示词从它拼）。
 */
export const DISCIPLINES = [
  { id: 'planning', label: '项目与时间管理', regulated: false, keywords: ['计划', '安排', '截止', '流程', '步骤', '准备', '日程'] },
  { id: 'finance', label: '家庭财务', regulated: false, keywords: ['钱', '费', '预算', '价格', '贵', '便宜', '账单', '缴', '还款', '保险', '理财'] },
  { id: 'travel', label: '出行规划', regulated: false, keywords: ['出行', '旅行', '机票', '火车', '高铁', '酒店', '自驾', '签证', '假期'] },
  { id: 'health', label: '健康与医学常识', regulated: true, keywords: ['医', '药', '体检', '病', '疫苗', '过敏', '睡眠', '运动', '饮食', '牙'] },
  { id: 'nutrition', label: '营养与饮食', regulated: false, keywords: ['吃', '饮食', '菜', '营养', '减肥', '餐'] },
  { id: 'psychology', label: '心理与行为', regulated: false, keywords: ['压力', '情绪', '焦虑', '习惯', '拖延', '沟通', '动力'] },
  { id: 'family', label: '家庭关系与育儿', regulated: false, keywords: ['孩子', '儿子', '女儿', '老婆', '老公', '父母', '妈', '爸', '家人', '学校', '生日'] },
  { id: 'education', label: '教育与学习', regulated: false, keywords: ['学', '课', '考试', '培训', '研学', '作业', '升学'] },
  { id: 'career', label: '职业发展', regulated: false, keywords: ['工作', '上班', '面试', '跳槽', '加班', '晋升', '同事'] },
  { id: 'law', label: '法律常识', regulated: true, keywords: ['合同', '租', '纠纷', '维权', '起诉', '证件', '身份证', '户口', '继承'] },
  { id: 'tax', label: '税务常识', regulated: true, keywords: ['税', '个税', '退税', '发票', '专项扣除'] },
  { id: 'investment', label: '投资常识', regulated: true, keywords: ['投资', '基金', '股票', '理财产品', '收益'] },
  { id: 'home', label: '居家与物业', regulated: false, keywords: ['房', '装修', '物业', '水电', '燃气', '家电', '维修', '搬家'] },
  { id: 'vehicle', label: '用车', regulated: false, keywords: ['车', '保养', '年检', '违章', '加油', '充电', '车险'] },
  { id: 'social', label: '人情与礼仪', regulated: false, keywords: ['礼物', '红包', '婚', '聚会', '请客', '拜访', '送'] },
  { id: 'risk', label: '风险与应急', regulated: false, keywords: ['安全', '风险', '应急', '备份', '丢', '骗', '防'] },
] as const;

export type DisciplineId = (typeof DISCIPLINES)[number]['id'];
const DISCIPLINE_IDS = DISCIPLINES.map((d) => d.id) as unknown as [DisciplineId, ...DisciplineId[]];

/** 各建议段的长度与数量上限（中文按字符计）。 */
export const ADVICE_LIMITS = {
  summary: 60,
  because: 3,
  becauseText: 50,
  perspectives: [3, 5],
  headline: 30,
  points: [2, 4],
  pointText: 80,
  risk: 60,
  tradeoffs: [1, 3],
  tradeoffText: 80,
  plan: [1, 6],
  step: 40,
  questions: 3,
  question: 40,
  replaced: 2,
} as const;

const s = (max: number, min = 1) => z.string().trim().min(min).max(max);

/** 引擎递交进来的建议（没有 version/disciplines/createdAt，那些由 Hearth 补）。 */
export const adviceInputSchema = z
  .object({
    /** 一句话综合结论 */
    summary: s(ADVICE_LIMITS.summary, 8),
    /** "因为你……"：结合主人记忆/偏好的个性化依据，至少 1 条 */
    because: z.array(s(ADVICE_LIMITS.becauseText, 4)).min(1).max(ADVICE_LIMITS.because),
    perspectives: z
      .array(
        z
          .object({
            discipline: z.enum(DISCIPLINE_IDS),
            headline: s(ADVICE_LIMITS.headline, 4),
            points: z.array(s(ADVICE_LIMITS.pointText, 6)).min(ADVICE_LIMITS.points[0]).max(ADVICE_LIMITS.points[1]),
            risk: s(ADVICE_LIMITS.risk).optional(),
          })
          .strict(),
      )
      .min(ADVICE_LIMITS.perspectives[0])
      .max(ADVICE_LIMITS.perspectives[1]),
    /** 专业之间的冲突与取舍 */
    tradeoffs: z
      .array(
        z
          .object({
            between: z.tuple([z.enum(DISCIPLINE_IDS), z.enum(DISCIPLINE_IDS)]),
            text: s(ADVICE_LIMITS.tradeoffText, 6),
          })
          .strict(),
      )
      .min(ADVICE_LIMITS.tradeoffs[0])
      .max(ADVICE_LIMITS.tradeoffs[1]),
    plan: z
      .array(
        z
          .object({
            step: s(ADVICE_LIMITS.step, 4),
            who: z.enum(['me', 'butler', 'family']),
            due: z
              .string()
              .regex(/^\d{4}-\d{2}-\d{2}$/)
              .optional(),
            /** 可一键执行的动作（与卡片按钮同一套，白名单同 CARD_TOOL_WHITELIST） */
            do: cardActionDoSchema.optional(),
          })
          .strict(),
      )
      .min(ADVICE_LIMITS.plan[0])
      .max(ADVICE_LIMITS.plan[1]),
    questions: z.array(s(ADVICE_LIMITS.question, 4)).max(ADVICE_LIMITS.questions).default([]),
    /** 引擎替换了 Hearth 预选的专业时说明理由（最多 2 个） */
    replaced: z
      .array(
        z
          .object({
            from: z.enum(DISCIPLINE_IDS),
            to: z.enum(DISCIPLINE_IDS),
            why: s(40, 4),
          })
          .strict(),
      )
      .max(ADVICE_LIMITS.replaced)
      .default([]),
    evidence: z
      .array(
        z
          .object({
            label: s(30),
            at: z.string().max(25).optional(),
            url: z
              .string()
              .url()
              .startsWith('https://')
              .optional(),
          })
          .strict(),
      )
      .max(6)
      .default([]),
    /** 本版相对上一版改了什么（第 2 版起必填，Hearth 校验） */
    changeNote: s(60).optional(),
  })
  .strict();

export type AdviceInput = z.infer<typeof adviceInputSchema>;

/** 存储与下发的完整形态（Hearth 补全的字段不允许引擎填）。 */
export type AdviceVersion = AdviceInput & {
  version: number;
  disciplines: Array<{ id: DisciplineId; label: string; regulated: boolean }>;
  disclaimer?: string;
  createdAt: string;
  sourceEngine: string | null;
};

/** 空话黑名单：命中即拒收（整条 point 只是这类话）。 */
export const VAGUE_PHRASES = [
  '注意安全',
  '合理安排',
  '视情况而定',
  '量力而行',
  '提前做好准备',
  '保持良好心态',
  '根据实际情况',
  '多加注意',
  '适当调整',
  '做好规划',
  '综合考虑',
  '因人而异',
  '具体问题具体分析',
  '酌情处理',
] as const;

/** 具体渠道词（R6.3）：命中其一即算"具体"。 */
export const SPECIFIC_CHANNELS = [
  '官网',
  'App',
  'APP',
  '小程序',
  '12306',
  '医院',
  '门诊',
  '社区',
  '窗口',
  '银行',
  '客服',
  '热线',
  '公众号',
  '营业厅',
  '派出所',
  '税务局',
  '个税',
] as const;

/**
 * "具体"判定（R6.3）：一条 point 至少满足一个——含数字；含日期/时间词；含具名方法/机构（「」《》“”括起）；
 * 含渠道词。导出供测试与 Android 共用逻辑说明。
 */
export function isSpecific(point: string): boolean {
  if (/\d/.test(point)) return true;
  if (/[一二三四五六七八九十两半]+(?:天|周|个月|月|年|小时|分钟|次|成|倍)/.test(point)) return true;
  if (/(今天|明天|后天|周[一二三四五六日末]|月底|月初|上午|下午|晚上)/.test(point)) return true;
  if (/[「《“][^」》”]{2,20}[」》”]/.test(point)) return true;
  return SPECIFIC_CHANNELS.some((c) => point.includes(c));
}

/** 空话判定：去掉标点后整条只是黑名单里的话（≤20 字）才算空话；长句里带一句空话不误伤。 */
export function isVague(point: string): boolean {
  const t = point.replace(/[，。！、\s]/g, '');
  return VAGUE_PHRASES.some((v) => t.includes(v)) && t.length <= 20;
}

/** 涉医疗/法律/税务/投资时的固定免责声明。 */
export const REGULATED_DISCLAIMER =
  '以上涉及医疗/法律/税务/投资的内容是通用信息，不替代医生、律师、税务师或持牌顾问的意见。';

/** 各 kind 的中文名（提示词与界面标签用）。 */
export const SUBJECT_LABELS: Record<SubjectKind, string> = {
  matter: '事务',
  plan: '计划',
  reminder: '提醒',
  goal: '目标',
  calendar: '日程',
  card: '卡片',
  topic: '话题',
};
