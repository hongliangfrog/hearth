import type { Autonomy, Charter, Goal, Tier } from './charter.js';
import type { CapabilityRegistry, CapabilityStatus } from './capabilities.js';

/**
 * 目标服务：把宪章中的“声明层级”与运行时状态（能力是否达标、用户是否调整过层级）合成“生效层级”，
 * 并回答“这条信息 / 这件事和哪些目标有关”。
 */

export interface GoalOverride {
  /** 用户在手机上调整的层级；为空表示沿用宪章 */
  tier?: Tier;
}

export interface GoalOverrides {
  get(goalId: string): GoalOverride | undefined;
}

export interface GoalView extends Goal {
  /** 宪章中声明的层级（或用户调整后的层级） */
  declaredTier: Tier;
  /** 生效层级：能力不满足时强制为 dormant */
  effectiveTier: Tier;
  /** 缺少的能力（effectiveTier 被压为 dormant 的原因） */
  missing: CapabilityStatus[];
  /** 能力已满足、但仍处于休眠：可以向主人提议唤醒 */
  canWake: boolean;
}

/** 某项事物（事务、账目、信号）的特征，用于匹配目标。 */
export interface LinkSubject {
  matterKind?: string;
  spendCategory?: string;
  text?: string;
}

const TIER_RANK: Record<Tier, number> = { focus: 0, watch: 1, dormant: 2 };
const AUTONOMY_RANK: Record<Autonomy, number> = { auto: 0, suggest: 1, human: 2 };

/** 工具 → 宪章里常用的动作名（goals.example.yaml 里的 remind / record / add_calendar …）。 */
const TOOL_ACTIONS: Record<string, string[]> = {
  matter_create: ['track', 'remind'],
  matter_update: ['track'],
  reminder_create: ['remind'],
  reminder_update: ['remind'],
  goal_log: ['record'],
  memory_save: ['record'],
};

export class GoalService {
  constructor(
    private readonly charter: Charter,
    private readonly caps: CapabilityRegistry,
    private readonly overrides: GoalOverrides,
  ) {}

  get maxFocus(): number {
    return this.charter.maxFocus;
  }

  view(goal: Goal): GoalView {
    const declaredTier = this.overrides.get(goal.id)?.tier ?? goal.tier;
    const missing = this.caps.missing(goal.requires);
    const effectiveTier: Tier = missing.length > 0 ? 'dormant' : declaredTier;
    return {
      ...goal,
      declaredTier,
      effectiveTier,
      missing,
      canWake: missing.length === 0 && declaredTier === 'dormant',
    };
  }

  all(): GoalView[] {
    return this.charter.goals
      .map((g) => this.view(g))
      .sort(
        (a, b) =>
          TIER_RANK[a.effectiveTier] - TIER_RANK[b.effectiveTier] || a.id.localeCompare(b.id),
      );
  }

  get(id: string): GoalView | undefined {
    const g = this.charter.goals.find((x) => x.id === id);
    return g ? this.view(g) : undefined;
  }

  /** 生效中的重点目标。 */
  focus(): GoalView[] {
    return this.all().filter((g) => g.effectiveTier === 'focus');
  }

  /** 与某项事物相关的、未休眠的目标（按层级排序）。 */
  linkedGoals(subject: LinkSubject): GoalView[] {
    return this.all().filter((g) => g.effectiveTier !== 'dormant' && matches(g, subject));
  }

  /**
   * 一件事的“最高层级”：它关联到的目标中层级最高的那个。
   * 没有关联到任何目标时返回 undefined（主动引擎按默认规则处理）。
   */
  topTier(subject: LinkSubject): Tier | undefined {
    const linked = this.linkedGoals(subject);
    return linked[0]?.effectiveTier;
  }

  /**
   * 目标宪章对某个工具调用的自主程度（docs/CAPABILITY_GAPS.md 7）。
   * - 关联目标：参数里显式的 goal，加上按标题 / 内容关键词匹配到的未休眠目标；
   * - 动作名：先查工具名本身（宪章里可以直接写 matter_create: suggest），再查通用动作别名；
   * - 多个目标给出不同程度时取最严格的（human > suggest > auto）。
   */
  autonomyFor(tool: string, args: Record<string, unknown>): Autonomy | undefined {
    const keys = [tool, ...(TOOL_ACTIONS[tool] ?? [])];
    const text = ['title', 'detail', 'content', 'note', 'text']
      .map((k) => args[k])
      .filter((v): v is string => typeof v === 'string')
      .join(' ');
    const goals = new Map<string, GoalView>();
    if (typeof args['goal'] === 'string') {
      const g = this.get(args['goal']);
      if (g) goals.set(g.id, g);
    }
    if (text) for (const g of this.linkedGoals({ text })) goals.set(g.id, g);
    let result: Autonomy | undefined;
    for (const g of goals.values()) {
      for (const k of keys) {
        const a = g.autonomy[k];
        if (a && (result === undefined || AUTONOMY_RANK[a] > AUTONOMY_RANK[result])) result = a;
      }
    }
    return result;
  }

  /** 能力已满足、可以唤醒的休眠目标。 */
  wakeable(): GoalView[] {
    return this.all().filter((g) => g.canWake);
  }

  /** 设置层级前的检查：重点目标不能超过上限。 */
  canSetFocus(goalId: string): boolean {
    const current = this.focus().filter((g) => g.id !== goalId).length;
    return current < this.charter.maxFocus;
  }
}

function matches(goal: Goal, s: LinkSubject): boolean {
  const l = goal.links;
  if (s.matterKind && l.matterKinds.includes(s.matterKind)) return true;
  if (s.spendCategory && l.spendCategories.includes(s.spendCategory)) return true;
  const text = s.text;
  if (text && l.keywords.some((k) => text.includes(k))) return true;
  return false;
}
