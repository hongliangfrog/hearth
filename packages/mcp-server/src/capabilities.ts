import type { DeviceCapability, Scope, Store } from '@hearth/store';

/*
 * 能力目录（docs/STEWARD.md 第 4、7 节）：管家能看什么、能做什么。
 * 目录 = 服务端内置能力 + 手机上报的能力清单；每项的开关由主人授权（capability_grant）。
 * 代码不关心某项能力拿来做什么——那由管家对照家庭目标自己判断。
 */

export type CapabilityState = 'enabled' | 'available' | 'needs_permission' | 'coming_soon';

export interface CapabilityView {
  id: string;
  title: string;
  description: string;
  kind: 'sense' | 'tool' | 'both';
  /** 来自哪里：device 手机、server 家里的 Hearth */
  origin: 'device' | 'server';
  state: CapabilityState;
  /** 手机侧提供的动作（只有 enabled 时才会变成管家的工具） */
  actions: DeviceCapability['actions'];
}

/** 服务端内置、或还没实现但管家应该知道存在的能力。 */
const SERVER_CAPABILITIES: Array<Omit<CapabilityView, 'state' | 'actions'> & { ready: boolean }> = [
  {
    id: 'email',
    title: '邮箱（只读）',
    description: '读取电子账单、订单、行程单、体检报告等邮件',
    kind: 'sense',
    origin: 'server',
    ready: false,
  },
  {
    id: 'web',
    title: '网页查询（只读）',
    description: '打开公开网页并摘要：查政策、学校通知、价格参考、营业时间。不登录、不填表、不下单',
    kind: 'tool',
    origin: 'server',
    ready: true,
  },
  {
    id: 'weather',
    title: '天气',
    description:
      '查家附近未来几天的天气（Open-Meteo，只发送城市或经纬度），用于出门、接送、晾晒、穿衣的提醒',
    kind: 'tool',
    origin: 'server',
    ready: true,
  },
];

/**
 * 当前成员的能力目录。
 * - 手机上报了、系统权限也有、主人打开了 → enabled
 * - 手机上报了、系统权限没有 → needs_permission（主人在 App 里打开时会先申请系统权限）
 * - 手机上报了、主人还没打开 → available
 * - 服务端还没实现 → coming_soon
 */
export function capabilityCatalog(store: Store, scope: Scope): CapabilityView[] {
  const grants = store.grants.enabled(scope);
  const device: CapabilityView[] = store.deviceManifests.forMember(scope).map((c) => ({
    id: c.id,
    title: c.title,
    description: c.description,
    kind: c.kind,
    origin: 'device',
    actions: c.actions,
    state: !c.permitted ? 'needs_permission' : grants.has(c.id) ? 'enabled' : 'available',
  }));
  const server: CapabilityView[] = SERVER_CAPABILITIES.filter(
    (s) => !device.some((d) => d.id === s.id),
  ).map(({ ready, ...s }) => ({
    ...s,
    actions: [],
    state: !ready ? 'coming_soon' : grants.has(s.id) ? 'enabled' : 'available',
  }));
  return [...device, ...server];
}

/** 已开启的能力 ID（观察接入与工具生成都以它为准）。 */
export function enabledCapabilities(store: Store, scope: Scope): Set<string> {
  return new Set(
    capabilityCatalog(store, scope)
      .filter((c) => c.state === 'enabled')
      .map((c) => c.id),
  );
}
