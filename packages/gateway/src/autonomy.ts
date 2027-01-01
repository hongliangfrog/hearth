import type { AutonomyProvider } from '@hearth/mcp-server';
import {
  DEFAULT_LEVEL,
  LEVEL_LABEL,
  clampLevel,
  effectiveLevel,
  levelFromLegacy,
  onApprovedAsIs,
  onEditedOrRejected,
  onUndoDowngrade,
  onUndone,
  shouldProposeUpgrade,
  upgradeProposalText,
} from '@hearth/policy';
import type { AutonomyLevel } from '@hearth/policy';
import type { Scope, Store } from '@hearth/store';

/*
 * 放手档位服务（需求 12）：
 *   - 把工具归到"事情类别"（提醒 / 记账 / 事务 / 记忆 / 家人 / 手机 / 其他）；
 *   - 生效档位 = min(全局默认档, 该类别档, 目标宪章的上限)；
 *   - 记录原样确认 / 撤销，连续 10 次原样确认提议升档，撤销一次降一档并写一条做事规矩。
 * 所有档位变化都写审计；升档只是"提议"，由主人点头才生效。
 */

export type AutonomyCategory = 'reminder' | 'finance' | 'matter' | 'memory' | 'family' | 'device' | 'other';

export const CATEGORY_LABEL: Readonly<Record<AutonomyCategory, string>> = {
  reminder: '提醒',
  finance: '记账与预算',
  matter: '事务',
  memory: '记忆',
  family: '替家人办事',
  device: '手机操作',
  other: '其他',
};

/** 工具 → 类别。导出供测试与设置页使用。 */
export function categoryOf(tool: { name: string; domain: string }): AutonomyCategory {
  const n = tool.name;
  if (n === 'family_remind') return 'family';
  if (tool.domain === 'reminder' || n.startsWith('reminder_')) return 'reminder';
  if (tool.domain === 'finance' || n.startsWith('finance_') || n.startsWith('budget_')) return 'finance';
  if (n.startsWith('matter_') || n.startsWith('plan_') || n.startsWith('playbook_')) return 'matter';
  if (tool.domain === 'memory' || n.startsWith('memory_')) return 'memory';
  if (n.startsWith('device_')) return 'device';
  return 'other';
}

export interface AutonomyServiceDeps {
  store: Store;
  /** 配置文件里的默认档与分类覆盖 */
  config: { defaultLevel: number; levels: Record<string, number> };
  /** 目标宪章对这个动作定的上限（旧三值），由 goals.autonomyFor 提供 */
  charter?: (tool: string, args: Record<string, unknown>) => 'auto' | 'suggest' | 'human' | undefined;
  /** 升档提议的推送 */
  propose?: (scope: Scope, p: { category: AutonomyCategory; from: AutonomyLevel; title: string; body: string }) => void;
  /** 降档后写入"做事规矩"（管家笔记） */
  writeRule?: (scope: Scope, rule: string) => void;
}

export class AutonomyService {
  constructor(private readonly deps: AutonomyServiceDeps) {}

  /** 当前每个类别的档位（含默认），给设置页展示。 */
  snapshot(scope: Scope): { defaultLevel: AutonomyLevel; categories: Array<{ category: AutonomyCategory; label: string; level: AutonomyLevel; streak: number; undos: number }> } {
    const saved = this.deps.store.autonomy.levels(scope);
    const def = clampLevel(saved['default'] ?? this.deps.config.defaultLevel ?? DEFAULT_LEVEL);
    const cats = (Object.keys(CATEGORY_LABEL) as AutonomyCategory[]).map((c) => {
      const st = this.deps.store.autonomy.stat(scope, c);
      return {
        category: c,
        label: CATEGORY_LABEL[c],
        level: this.levelOfCategory(scope, c),
        streak: st.streak,
        undos: st.undos,
      };
    });
    return { defaultLevel: def, categories: cats };
  }

  private levelOfCategory(scope: Scope, c: AutonomyCategory): AutonomyLevel {
    const saved = this.deps.store.autonomy.levels(scope);
    const def = saved['default'] ?? this.deps.config.defaultLevel ?? DEFAULT_LEVEL;
    const own = saved[c] ?? this.deps.config.levels[c];
    return clampLevel(own ?? def);
  }

  /** 主人在设置里手动设档。 */
  setLevel(scope: Scope, category: AutonomyCategory | 'default', level: number): AutonomyLevel {
    const l = clampLevel(level);
    this.deps.store.autonomy.setLevel(scope, category, l);
    this.deps.store.audit.write({
      householdId: scope.householdId,
      memberId: scope.memberId,
      actor: `member:${scope.memberId}`,
      action: 'autonomy.set',
      decision: 'ok',
      detail: { category, level: l, label: LEVEL_LABEL[l] },
    });
    return l;
  }

  /** 给执行器的提供者。 */
  provider(): AutonomyProvider {
    return {
      resolve: (caller, tool, args) => {
        const scope = caller;
        const cat = categoryOf(tool);
        const own = this.levelOfCategory(scope, cat);
        const charter = levelFromLegacy(this.deps.charter?.(tool.name, args));
        const level = effectiveLevel([own, charter]);
        // 第 3 档"熟悉的事"看该类别被原样批准的次数
        const approvedBefore = this.deps.store.autonomy.stat(scope, cat).approvals;
        return { level, approvedBefore };
      },
      onDecision: (caller, tool, outcome) => this.record(caller, tool, outcome),
    };
  }

  /** 记录一次确认结果；连续原样确认达到门槛时提议升档（同一类别 7 天内只提一次）。 */
  record(scope: Scope, tool: { name: string; domain: string }, outcome: 'approved_as_is' | 'edited_or_rejected'): void {
    const cat = categoryOf(tool);
    const cur = this.deps.store.autonomy.stat(scope, cat);
    const next = outcome === 'approved_as_is' ? onApprovedAsIs(cur) : onEditedOrRejected(cur);
    const level = this.levelOfCategory(scope, cat);
    let proposedAt = cur.proposedAt;
    if (outcome === 'approved_as_is' && shouldProposeUpgrade(next, level)) {
      const recently = proposedAt && Date.now() - Date.parse(proposedAt) < 7 * 86_400_000;
      if (!recently) {
        const p = upgradeProposalText(CATEGORY_LABEL[cat], level);
        this.deps.propose?.(scope, { category: cat, from: level, ...p });
        proposedAt = new Date().toISOString();
      }
    }
    this.deps.store.autonomy.saveStat(scope, { category: cat, ...next, proposedAt });
  }

  /** 主人同意升档（点了提议的按钮）。 */
  acceptUpgrade(scope: Scope, category: AutonomyCategory): AutonomyLevel {
    const cur = this.levelOfCategory(scope, category);
    const next = this.setLevel(scope, category, cur + 1);
    const st = this.deps.store.autonomy.stat(scope, category);
    this.deps.store.autonomy.saveStat(scope, { ...st, streak: 0, proposedAt: null });
    return next;
  }

  /** 主人撤销了管家自动做的事：降一档，写一条做事规矩。 */
  onUndo(scope: Scope, tool: { name: string; domain: string }, what: string): { level: AutonomyLevel } {
    const cat = categoryOf(tool);
    const cur = this.deps.store.autonomy.stat(scope, cat);
    this.deps.store.autonomy.saveStat(scope, { category: cat, ...onUndone(cur), proposedAt: cur.proposedAt });
    const d = onUndoDowngrade(this.levelOfCategory(scope, cat), CATEGORY_LABEL[cat], what);
    this.setLevel(scope, cat, d.level);
    this.deps.writeRule?.(scope, d.rule);
    return { level: d.level };
  }
}

/** 日志条目类型 → 工具（撤销时用来判断是哪一类事）。 */
export function toolOfJournalKind(kind: string): { name: string; domain: string } {
  if (kind.startsWith('reminder')) return { name: 'reminder_create', domain: 'reminder' };
  if (kind.startsWith('matter')) return { name: 'matter_create', domain: 'butler' };
  if (kind.startsWith('memory')) return { name: 'memory_save', domain: 'memory' };
  if (kind.startsWith('txn') || kind.startsWith('finance')) return { name: 'finance_record', domain: 'finance' };
  return { name: kind, domain: 'other' };
}
