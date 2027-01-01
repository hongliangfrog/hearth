import { nowIso } from '@hearth/core';
import type { Db } from '../db.js';

/**
 * 运行时设置（可在 API 中修改），优先级高于配置文件中的默认值。
 * 例：默认引擎、仅本地模式。
 */
export interface RuntimeSettings {
  defaultEngine?: string;
  localOnly?: boolean;
  /**
   * 手机端云端智能体可以使用的家庭工具范围（docs/AGENT_RUNTIMES.md 4.2）：
   * off 不允许（默认）；chat 只对话、不下发工具；read 只读工具；all 全部工具（写操作仍按授权规则）。
   */
  deviceAgentScope?: DeviceAgentScope;
  /** 管家人设（docs/BENCHMARK_MUSE.md M2）：名字与说话风格 */
  persona?: Persona;
  /** 管家偏好（docs/ENTERPRISE_ROUNDS.md R1.1）：免打扰、每日上限、主动程度 */
  butlerPrefs?: ButlerPrefs;
  /** 暂停管家到这个时刻（ISO）；'forever' 表示手动恢复前一直暂停（R1.2） */
  pausedUntil?: string | null;
  /**
   * 手机直连云端的月度 token 预算（docs/shengji/UPGRADE_REQUIREMENTS.md C-5）。
   * 手机上报的直连用量计入这里；超额时手机应降级到端侧模型。null 表示不设上限。
   */
  deviceCloudBudgetTokens?: number | null;
}

/** 直连预算默认值：与主机主力模型同量级的保守起步，按实际用量再调。 */
export const DEFAULT_DEVICE_CLOUD_BUDGET_TOKENS = 20_000_000;

/** 主动程度：quiet 安静（只推紧急、少醒来）；balanced 适中；active 积极。 */
export type Proactivity = 'quiet' | 'balanced' | 'active';

export interface ButlerPrefs {
  /** 免打扰开始、结束（本地 HH:mm） */
  quietStart: string;
  quietEnd: string;
  /** 每天主动推送上限 */
  dailyLimit: number;
  proactivity: Proactivity;
}

export const DEFAULT_BUTLER_PREFS: ButlerPrefs = {
  quietStart: '22:30',
  quietEnd: '07:30',
  dailyLimit: 5,
  proactivity: 'balanced',
};

/** 当前是否处于暂停状态。 */
export function isPaused(s: RuntimeSettings, now = new Date()): boolean {
  if (!s.pausedUntil) return false;
  if (s.pausedUntil === 'forever') return true;
  const t = Date.parse(s.pausedUntil);
  return Number.isFinite(t) && t > now.getTime();
}

export type DeviceAgentScope = 'off' | 'chat' | 'read' | 'all';

export interface Persona {
  /** 管家的名字，例如“阿福” */
  name: string;
  /** concise 简洁干练；warm 温暖体贴；playful 轻松幽默；formal 正式稳重 */
  style: 'concise' | 'warm' | 'playful' | 'formal';
  /** 头像（一个表情符号） */
  emoji?: string;
  /** 主人补充的要求，例如“叫我老板”“多用短句” */
  extra?: string;
  /**
   * 开始陪伴的日期（YYYY-MM-DD，需求 11.7）。第一次写入人设时填当天，
   * 之后改名字 / 风格不会把它重置成今天。
   */
  since?: string;
}

const KEYS: readonly (keyof RuntimeSettings)[] = [
  'defaultEngine',
  'localOnly',
  'deviceAgentScope',
  'persona',
  'butlerPrefs',
  'pausedUntil',
  'deviceCloudBudgetTokens',
];

export class SettingsRepo {
  constructor(private readonly db: Db) {}

  get(householdId: string): RuntimeSettings {
    const rows = this.db
      .prepare<
        [string],
        { key: string; value_json: string }
      >('SELECT key, value_json FROM setting WHERE household_id = ?')
      .all(householdId);
    const result: Record<string, unknown> = {};
    for (const r of rows) {
      if ((KEYS as readonly string[]).includes(r.key))
        result[r.key] = JSON.parse(r.value_json) as unknown;
    }
    return result as RuntimeSettings;
  }

  set(householdId: string, patch: RuntimeSettings): RuntimeSettings {
    const now = nowIso();
    const upsert = this.db.prepare(
      `INSERT INTO setting (household_id, key, value_json, updated_at) VALUES (?, ?, ?, ?)
       ON CONFLICT (household_id, key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at`,
    );
    this.db.transaction(() => {
      for (const key of KEYS) {
        let value = patch[key];
        if (key === 'persona' && value !== undefined) {
          // 陪伴开始日只能更早、不能更晚：没给就填今天，给了但库里已有就用库里的
          const prev = this.get(householdId).persona?.since;
          const next = (value as Persona).since;
          value = { ...(value as Persona), since: prev ?? next ?? now.slice(0, 10) };
        }
        if (value !== undefined) upsert.run(householdId, key, JSON.stringify(value), now);
      }
    })();
    return this.get(householdId);
  }
}
