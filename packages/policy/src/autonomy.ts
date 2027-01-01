/*
 * 放手档位（需求 12.1、12.2、12.3）：按事情类别决定管家可以自己做到哪一步。
 *
 * 六档：
 *   0 只问不做     —— 只回答和建议，任何写操作都先问
 *   1 事事确认     —— 可以起草、准备，每个写操作都要主人确认
 *   2 本地可撤销自动 —— 建提醒、记忆、事务这类本地可撤销的写操作自动做；对外的要确认（默认）
 *   3 熟悉的事自动  —— 同 2，且主人以前批准过的同类对外小事（如给家人提醒）也自动
 *   4 多数自动     —— 对外但可撤销的也自动，不可撤销的要确认
 *   5 全自动       —— 除硬限制外全部自动
 *
 * 硬限制（Hard_Limit）永远优先，任何档位都不能越过：付款 / 转账、签署、医疗决定、
 * 以主人名义对外发送、删除数据。它们只能"交回主人"或"每次确认"，不随档位变化。
 *
 * 生效档位 = min(全局默认, 该类别档位, 目标宪章给的上限)，取最小值——任何一层想收紧都生效。
 */

export type AutonomyLevel = 0 | 1 | 2 | 3 | 4 | 5;
export const LEVEL_MIN: AutonomyLevel = 0;
export const LEVEL_MAX: AutonomyLevel = 5;
export const DEFAULT_LEVEL: AutonomyLevel = 2;

export const LEVEL_LABEL: Readonly<Record<AutonomyLevel, string>> = {
  0: '只问不做',
  1: '事事确认',
  2: '本地小事自动',
  3: '熟悉的事自动',
  4: '多数自动',
  5: '全自动（硬限制除外）',
};

export function clampLevel(n: number): AutonomyLevel {
  return Math.max(LEVEL_MIN, Math.min(LEVEL_MAX, Math.trunc(n))) as AutonomyLevel;
}

/** 旧的三值自主程度 → 档位（兼容目标宪章里的 auto / suggest / human）。 */
export function levelFromLegacy(a: 'auto' | 'suggest' | 'human' | undefined): AutonomyLevel | undefined {
  if (a === undefined) return undefined;
  return a === 'human' ? 0 : a === 'suggest' ? 1 : 4;
}

/** 生效档位：取各层的最小值；没有任何约定时用默认档。 */
export function effectiveLevel(layers: Array<number | undefined>, fallback: AutonomyLevel = DEFAULT_LEVEL): AutonomyLevel {
  const vals = layers.filter((x): x is number => typeof x === 'number' && Number.isFinite(x));
  return vals.length === 0 ? fallback : clampLevel(Math.min(...vals));
}

// ---------------------------------------------------------------------------
// 硬限制
// ---------------------------------------------------------------------------

export type HardLimit = 'payment' | 'signing' | 'medical' | 'send_as_owner' | 'delete_data';

export interface ActionShape {
  name: string;
  domain: string;
  risk: 'read' | 'write' | 'destructive' | 'external';
  external: boolean;
  reversible: boolean;
}

const HARD_NAME: ReadonlyArray<[RegExp, HardLimit]> = [
  [/(^|_)(pay|payment|transfer|remit)(_|$)/, 'payment'],
  [/(^|_)(sign|contract)(_|$)/, 'signing'],
  [/(^|_)(diagnos|prescribe|medication_decide)/, 'medical'],
  // 以主人名义发出去：短信 / 邮件 / 消息的"发送"（起草不算，起草只是准备）
  [/^(device_send|email_send|message_send|sms_send|send_)/, 'send_as_owner'],
];

/** 这个动作是不是触碰硬限制。返回具体是哪一条；不触碰返回 undefined。 */
export function hardLimitOf(a: ActionShape): HardLimit | undefined {
  if (a.domain === 'payment' || a.domain === 'transfer') return 'payment';
  for (const [re, limit] of HARD_NAME) if (re.test(a.name)) return limit;
  // 删除数据：破坏性且不可撤销
  if (a.risk === 'destructive' && !a.reversible) return 'delete_data';
  return undefined;
}

export const HARD_LIMIT_LABEL: Readonly<Record<HardLimit, string>> = {
  payment: '付款和转账由你本人完成',
  signing: '签署合同由你本人完成',
  medical: '医疗决定由你和医生做',
  send_as_owner: '以你的名义对外发送要你点发送',
  delete_data: '删除数据要你确认',
};

// ---------------------------------------------------------------------------
// 按档位决策
// ---------------------------------------------------------------------------

export type AutonomyDecision =
  | { kind: 'allow'; rule: string }
  | { kind: 'confirm'; rule: string; reason: string }
  | { kind: 'handoff'; rule: string; reason: string };

export interface DecideInput {
  action: ActionShape;
  level: AutonomyLevel;
  /** 主人以前原样批准过同类对外动作的次数（第 3 档用） */
  approvedBefore?: number;
}

/** 根据档位对一个动作做决策。硬限制先于一切。只收紧或维持，不会放宽 PolicyEngine 的硬规则。 */
export function decideByLevel(input: DecideInput): AutonomyDecision {
  const { action: a, level } = input;
  if (a.risk === 'read') return { kind: 'allow', rule: 'autonomy.read' };

  const hard = hardLimitOf(a);
  if (hard === 'payment' || hard === 'signing' || hard === 'medical') {
    return { kind: 'handoff', rule: `hard.${hard}`, reason: HARD_LIMIT_LABEL[hard] };
  }
  if (hard === 'send_as_owner' || hard === 'delete_data') {
    return { kind: 'confirm', rule: `hard.${hard}`, reason: HARD_LIMIT_LABEL[hard] };
  }

  if (level === 0) {
    return { kind: 'confirm', rule: 'autonomy.l0', reason: '现在是“只问不做”档，所有写操作都先问你' };
  }
  if (level === 1) {
    return { kind: 'confirm', rule: 'autonomy.l1', reason: '现在是“事事确认”档，写操作都要你点头' };
  }

  const local = !a.external && a.reversible && a.risk === 'write';
  if (local) return { kind: 'allow', rule: `autonomy.l${level}.local` };

  if (level === 2) {
    return { kind: 'confirm', rule: 'autonomy.l2.outward', reason: '这个操作会影响家庭之外或无法撤销，需要你确认' };
  }
  if (level === 3) {
    const familiar = a.external && a.reversible && (input.approvedBefore ?? 0) >= 3;
    return familiar
      ? { kind: 'allow', rule: 'autonomy.l3.familiar' }
      : { kind: 'confirm', rule: 'autonomy.l3.new', reason: '这类对外的事你还没放手过，先确认一次' };
  }
  if (level === 4) {
    return a.reversible
      ? { kind: 'allow', rule: 'autonomy.l4.reversible' }
      : { kind: 'confirm', rule: 'autonomy.l4.irreversible', reason: '这个操作无法撤销，需要你确认' };
  }
  return { kind: 'allow', rule: 'autonomy.l5' };
}

// ---------------------------------------------------------------------------
// 升降档（需求 12.3）
// ---------------------------------------------------------------------------

export interface StatState {
  streak: number;
  approvals: number;
  undos: number;
}

export const UPGRADE_STREAK = 10;

/** 主人原样确认了一次：连续计数 +1。 */
export function onApprovedAsIs(s: StatState): StatState {
  return { streak: s.streak + 1, approvals: s.approvals + 1, undos: s.undos };
}

/** 主人改了参数再确认 / 拒绝：连续计数清零（不算"原样"）。 */
export function onEditedOrRejected(s: StatState): StatState {
  return { ...s, streak: 0 };
}

/** 主人撤销了管家自动做的事：连续计数清零，撤销数 +1。 */
export function onUndone(s: StatState): StatState {
  return { streak: 0, approvals: s.approvals, undos: s.undos + 1 };
}

/** 是否该向主人提议升一档：连续 10 次原样确认，且还没到最高档、也没有刚被降过。 */
export function shouldProposeUpgrade(s: StatState, level: AutonomyLevel): boolean {
  return s.streak >= UPGRADE_STREAK && level < LEVEL_MAX;
}

/** 撤销一次就降一档（不低于 0），并给出要写进"做事规矩"的一句话。 */
export function onUndoDowngrade(
  level: AutonomyLevel,
  category: string,
  what: string,
): { level: AutonomyLevel; rule: string } {
  const next = clampLevel(level - 1);
  return {
    level: next,
    rule: `主人撤销了我自动做的「${what}」（${category}）。这类事先问再做，直到他重新放手。`,
  };
}

/** 升档提议的文案。 */
export function upgradeProposalText(category: string, level: AutonomyLevel): { title: string; body: string } {
  const to = clampLevel(level + 1);
  return {
    title: `「${category}」这类事可以多放手一点吗？`,
    body: `这类事你已经连续 ${UPGRADE_STREAK} 次原样批准了。要把它从「${LEVEL_LABEL[level]}」升到「${LEVEL_LABEL[to]}」吗？付款、签署等硬限制不受影响。`,
  };
}
