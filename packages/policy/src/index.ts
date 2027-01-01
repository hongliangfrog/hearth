import type { Origin } from '@hearth/core';

import { decideByLevel } from './autonomy.js';
import type { AutonomyLevel } from './autonomy.js';

export * from './autonomy.js';

/**
 * 授权决策（PolicyEngine）。所有写操作在执行前都要调用。
 *
 * 决策分三层，从上到下优先：
 * 1. 硬规则：写在代码里，智能体无法修改（本文件）；
 * 2. 授权规则（Grant）：用户设置的额度与白名单（P3 实现，接口已预留）；
 * 3. 默认规则：只读和可撤销的本地写入 → allow；删除、对外、不可逆 → confirm。
 */

export type Risk = 'read' | 'write' | 'destructive' | 'external';

export interface ActionContext {
  memberId: string;
  origin: Origin;
  domain: string;
  action: string;
  risk: Risk;
  /** 是否影响家庭之外（发邮件、付款、预约） */
  external: boolean;
  reversible: boolean;
  amount?: { value: number; currency: string };
  counterparty?: string;
  /**
   * 目标宪章给这个动作定的自主程度（docs/CAPABILITY_GAPS.md 7）：
   * human → 交给本人；suggest → 写操作需要确认；auto / 未设置 → 按默认规则。
   * 只能收紧、不能放宽硬规则。
   */
  autonomy?: 'auto' | 'suggest' | 'human';
  /**
   * 放手档位 0–5（需求 12）：已经取过各层最小值的生效档位。
   * 只会收紧：档位低于默认时把本来会自动执行的写操作改成确认；
   * 档位高于默认也不会放宽硬规则和默认的"对外 / 不可撤销要确认"——那是档位 3–5 在 decideByLevel 里明确放开的部分。
   */
  level?: AutonomyLevel;
  /** 主人以前原样批准过同类对外动作的次数（第 3 档用） */
  approvedBefore?: number;
}

export type Decision =
  | { kind: 'allow'; rule: string; grantId?: string }
  | { kind: 'confirm'; rule: string; reason: string }
  | { kind: 'handoff'; rule: string; reason: string }
  | { kind: 'deny'; rule: string; reason: string };

/** 授权规则来源（P3：从 grant 表读取）。 */
export interface GrantProvider {
  match(ctx: ActionContext): { grantId: string } | undefined;
}

export interface PolicyState {
  /** 全局暂停：所有写操作转为需要确认 */
  paused: boolean;
}

/** P3 之前永远不开放的动作（付款、转账等）。 */
const HARD_DENIED_DOMAINS = new Set(['payment', 'transfer']);

export class PolicyEngine {
  constructor(
    private readonly state: () => PolicyState,
    private readonly grants?: GrantProvider,
  ) {}

  decide(ctx: ActionContext): Decision {
    // ---- 1. 硬规则 ----
    if (HARD_DENIED_DOMAINS.has(ctx.domain) || ctx.amount !== undefined) {
      return {
        kind: 'handoff',
        rule: 'hard.money_requires_human',
        reason: '涉及资金的操作由你本人完成，我可以帮你准备好材料',
      };
    }
    if (ctx.risk === 'read') {
      return { kind: 'allow', rule: 'default.read' };
    }
    if (this.state().paused) {
      return { kind: 'confirm', rule: 'hard.paused', reason: '已开启暂停，所有写操作都需要你确认' };
    }
    if (ctx.origin === 'untrusted_content' && (ctx.external || ctx.risk !== 'write')) {
      return {
        kind: 'confirm',
        rule: 'hard.untrusted_origin',
        reason: '这个操作由外部内容（邮件、网页、文档）触发，需要你确认',
      };
    }

    // ---- 1.5 目标宪章的自主程度（只收紧）----
    if (ctx.autonomy === 'human') {
      return {
        kind: 'handoff',
        rule: 'charter.human',
        reason: '按家里定的规矩，这件事由你本人来做，我可以帮你准备好',
      };
    }
    if (ctx.autonomy === 'suggest') {
      return {
        kind: 'confirm',
        rule: 'charter.suggest',
        reason: '按家里定的规矩，这类事我先提建议，你确认后再做',
      };
    }

    // ---- 1.6 放手档位（需求 12）----
    // 硬限制（付款 / 签署 / 医疗 / 以主人名义发送 / 删除）在上面的 decideByLevel 里永远先判。
    // 档位 0、1 和硬限制收紧；档位 ≥ 3 时，对外但可撤销的动作按档位放开（此时跳过默认的 external 确认）。
    if (ctx.level !== undefined) {
      const d = decideByLevel({
        action: {
          name: ctx.action,
          domain: ctx.domain,
          risk: ctx.risk,
          external: ctx.external,
          reversible: ctx.reversible,
        },
        level: ctx.level,
        approvedBefore: ctx.approvedBefore,
      });
      if (d.kind === 'handoff') return { kind: 'handoff', rule: d.rule, reason: d.reason };
      if (d.kind === 'confirm') return { kind: 'confirm', rule: d.rule, reason: d.reason };
      // allow：档位明确放行（包括档位 3–5 对外但可撤销的动作），不再落入默认的 external 确认
      return { kind: 'allow', rule: d.rule };
    }

    // ---- 2. 授权规则（P3）----
    const grant = this.grants?.match(ctx);
    if (grant) return { kind: 'allow', rule: 'grant', grantId: grant.grantId };

    // ---- 3. 默认规则 ----
    if (ctx.external) {
      return {
        kind: 'confirm',
        rule: 'default.external',
        reason: '这个操作会影响家庭之外，需要你确认',
      };
    }
    if (ctx.risk === 'destructive' || !ctx.reversible) {
      return {
        kind: 'confirm',
        rule: 'default.destructive',
        reason: '这个操作无法撤销，需要你确认',
      };
    }
    return { kind: 'allow', rule: 'default.reversible_write' };
  }
}
