import { formatLocal } from '@hearth/core';
import type { Scope, Store } from '@hearth/store';

/*
 * 自检（docs/CAPABILITY_GAPS.md 12）：管家自己坏了要先知道，而不是等主人发现“怎么不提醒了”。
 * 检查项通过探针注入，本模块不依赖模型网关 / 引擎的实现。
 * 发现问题时给管理员生成一条 system.health 推送（每天每项最多一次）。
 */

const HOUR = 3_600_000;

export interface HealthCheck {
  id: string;
  label: string;
  ok: boolean;
  detail?: string;
}

export interface HealthReport {
  ok: boolean;
  checkedAt: string;
  checks: HealthCheck[];
}

export interface HealthProbes {
  /** 模型来源：至少一个可用即可 */
  models?: () => Array<{ id: string; healthy: boolean | null; lastError: string | null }>;
  /** 默认引擎健康检查 */
  engine?: () => Promise<{ id: string; ok: boolean; detail?: string }>;
  /** 最近一次备份时间（ISO），没有备份返回 null */
  lastBackupAt?: () => string | null;
}

export class SelfCheck {
  private last: HealthReport | undefined;

  constructor(
    private readonly deps: { store: Store; probes: HealthProbes; now?: () => Date },
    private readonly tz: string,
  ) {}

  private now(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  /** 最近一次自检结果（接口直接返回，不重复探测）。 */
  latest(): HealthReport | undefined {
    return this.last;
  }

  async run(): Promise<HealthReport> {
    const now = this.now();
    const checks: HealthCheck[] = [];
    const { probes } = this.deps;

    if (probes.models) {
      const list = probes.models();
      const up = list.filter((m) => m.healthy !== false);
      checks.push({
        id: 'models',
        label: '模型',
        ok: list.length === 0 || up.length > 0,
        detail:
          up.length > 0
            ? `${up.length}/${list.length} 个来源可用`
            : (list[0]?.lastError ?? '全部来源不可用'),
      });
    }

    if (probes.engine) {
      try {
        const e = await probes.engine();
        checks.push({
          id: 'engine',
          label: '智能体引擎',
          ok: e.ok,
          detail: e.ok ? e.id : `${e.id}：${e.detail ?? '不可用'}`,
        });
      } catch (err) {
        checks.push({
          id: 'engine',
          label: '智能体引擎',
          ok: false,
          detail: err instanceof Error ? err.message : String(err),
        });
      }
    }

    // 手机信号：配对过的设备超过 24 小时没有上报，多半是被系统杀了后台或权限被收回
    const stale = this.staleDevices(now);
    checks.push({
      id: 'signals',
      label: '手机信号',
      ok: stale.length === 0,
      detail:
        stale.length === 0
          ? '正常'
          : `${stale.map((s) => s.label).join('、')} 超过 24 小时没有上报`,
    });

    if (probes.lastBackupAt) {
      const at = probes.lastBackupAt();
      const ok = at !== null && now.getTime() - new Date(at).getTime() < 48 * HOUR;
      checks.push({
        id: 'backup',
        label: '备份',
        ok,
        detail: at ? `最近一次 ${formatLocal(new Date(at), this.tz).slice(0, 16)}` : '还没有备份',
      });
    }

    const report: HealthReport = {
      ok: checks.every((c) => c.ok),
      checkedAt: now.toISOString(),
      checks,
    };
    this.last = report;
    this.notify(report, now);
    return report;
  }

  private staleDevices(now: Date): Array<{ tokenId: string; label: string }> {
    const since = new Date(now.getTime() - 24 * HOUR).toISOString();
    const rows = this.deps.store.db
      .prepare<
        [],
        { device_token_id: string; last: string }
      >('SELECT device_token_id, MAX(received_at) AS last FROM signal GROUP BY device_token_id')
      .all();
    const household = this.deps.store.households.getPrimary();
    if (!household) return [];
    const tokens = new Map(this.deps.store.tokens.list(household.id).map((t) => [t.id, t]));
    return (
      rows
        .filter((r) => r.last < since)
        .map((r) => ({ r, t: tokens.get(r.device_token_id) }))
        // 已吊销的设备不算
        .filter((x) => x.t && x.t.revokedAt === null)
        .map((x) => ({ tokenId: x.r.device_token_id, label: x.t?.label ?? '手机' }))
    );
  }

  private notify(report: HealthReport, now: Date): void {
    const household = this.deps.store.households.getPrimary();
    if (!household) return;
    const admin = this.deps.store.households
      .listMembers(household.id)
      .find((m) => m.role === 'admin');
    if (!admin) return;
    const scope: Scope = { householdId: household.id, memberId: admin.id };
    const day = formatLocal(now, this.tz).slice(0, 10);
    for (const c of report.checks) {
      if (c.ok) continue;
      this.deps.store.nudges.create(scope, {
        matterId: null,
        dedupeKey: `health:${c.id}:${day}`,
        category: 'system.health',
        tier: 'digest',
        title: `管家自检：${c.label}异常`,
        body: c.detail ?? '',
        actions: [],
        notBefore: now,
        expiresAt: new Date(now.getTime() + 24 * HOUR),
        attempt: 1,
      });
    }
  }
}
