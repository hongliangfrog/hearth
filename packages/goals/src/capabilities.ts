/*
 * 能力阶梯与能力注册表（docs/BUTLER_VISION.md 3.3、4.3）。
 *
 * 能力是“管家现在能做好什么”的客观记录，由评测决定，而不是由配置声明：
 * - 规则类能力（stage 1）由 Hearth 自带的规则实现，随代码一起通过单元测试，默认可用；
 * - 模型类能力（stage 2~4）需要用 evals/capabilities 中的评测集验证，分数达标后写入注册表。
 * 目标的 requires 只要有一项未达标，这个目标就只能处于休眠。
 */

export type Stage = 1 | 2 | 3 | 4;

export interface CapabilityDef {
  stage: Stage;
  label: string;
  /** 由规则实现、无需模型评测即可用 */
  builtin: boolean;
  /** 评测达标线（0~1）；builtin 能力无此项 */
  threshold?: number;
}

export const CAPABILITIES: Record<string, CapabilityDef> = {
  // ① 规则 + 小模型
  'extract.sms_notification': { stage: 1, label: '从短信和通知中抽取要点', builtin: true },
  'reminder.schedule': { stage: 1, label: '按时提醒', builtin: true },
  'finance.categorize': { stage: 1, label: '按商户自动分类记账', builtin: true },
  'briefing.daily': { stage: 1, label: '生成每日简报', builtin: true },
  'tool.call': { stage: 1, label: '可靠地调用家庭工具', builtin: false, threshold: 0.9 },
  // 演化线评测集（EVOLUTION_PLAN §7）：落库准确率与"我的 X"问答，样本在 evals/facts/
  'extract-300': { stage: 2, label: '聊天短信通知抽取结构化事实', builtin: false, threshold: 0.9 },
  'facts-query-50': { stage: 2, label: '凭账本回答"我的 X"并附出处', builtin: false, threshold: 0.9 },
  // ② 更强的模型
  'summarize.weekly': { stage: 2, label: '汇总一周情况并给出建议', builtin: false, threshold: 0.8 },
  'vision.document': {
    stage: 2,
    label: '看懂票据、证件、报告图片',
    builtin: false,
    threshold: 0.85,
  },
  'extract.freeform': {
    stage: 2,
    label: '从非固定格式的文字中抽取约定和截止日期',
    builtin: false,
    threshold: 0.85,
  },
  // ③ 专业级推理
  'ocr.handwriting': { stage: 3, label: '识别手写作业和试卷', builtin: false, threshold: 0.85 },
  'reasoning.math_error_analysis': {
    stage: 3,
    label: '数学错题归因',
    builtin: false,
    threshold: 0.8,
  },
  'reasoning.medical_report': { stage: 3, label: '解读体检报告', builtin: false, threshold: 0.85 },
  'reasoning.finance_planning': {
    stage: 3,
    label: '家庭财务规划建议',
    builtin: false,
    threshold: 0.8,
  },
  // ④ 长时自主执行
  'agent.long_horizon': {
    stage: 4,
    label: '长时间自主推进多步骤任务',
    builtin: false,
    threshold: 0.8,
  },
  'agent.phone_operation': {
    stage: 4,
    label: '在手机其他 App 里代为操作',
    builtin: false,
    threshold: 0.95,
  },
};

/** 信息来源（与手机端权限对应，见 BUTLER_VISION 7.2）。 */
export const SOURCES: Record<string, string> = {
  sms: '短信',
  notification: '系统通知',
  calendar: '日历',
  photos: '相册',
  share: '分享入口',
  usage: '应用使用情况',
  location: '位置 / 到家离家',
  health: '健康数据',
  contacts: '联系人',
  call_log: '通话记录',
  email: '邮箱',
  manual: '手动记录',
};

export interface CapabilityStatus {
  id: string;
  label: string;
  stage: Stage;
  available: boolean;
  /** 最近一次评测得分（builtin 为 1） */
  score: number | null;
  /** 评测时使用的模型 / 引擎组合 */
  evaluatedWith: string | null;
  evaluatedAt: string | null;
}

/** 评测结果来源（由 store 实现，持久化到数据库）。 */
export interface CapabilityScores {
  get(id: string): { score: number; evaluatedWith: string; evaluatedAt: string } | undefined;
}

export class CapabilityRegistry {
  constructor(private readonly scores: CapabilityScores) {}

  status(id: string): CapabilityStatus {
    const def = CAPABILITIES[id];
    if (!def)
      return {
        id,
        label: id,
        stage: 4,
        available: false,
        score: null,
        evaluatedWith: null,
        evaluatedAt: null,
      };
    if (def.builtin) {
      return {
        id,
        label: def.label,
        stage: def.stage,
        available: true,
        score: 1,
        evaluatedWith: 'builtin',
        evaluatedAt: null,
      };
    }
    const s = this.scores.get(id);
    return {
      id,
      label: def.label,
      stage: def.stage,
      available: s !== undefined && s.score >= (def.threshold ?? 1),
      score: s?.score ?? null,
      evaluatedWith: s?.evaluatedWith ?? null,
      evaluatedAt: s?.evaluatedAt ?? null,
    };
  }

  all(): CapabilityStatus[] {
    return Object.keys(CAPABILITIES).map((id) => this.status(id));
  }

  /** 缺哪些能力（空数组表示全部满足）。 */
  missing(requires: readonly string[]): CapabilityStatus[] {
    return requires.map((id) => this.status(id)).filter((s) => !s.available);
  }
}
