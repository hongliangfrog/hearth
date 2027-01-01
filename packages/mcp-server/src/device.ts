import { HearthError } from '@hearth/core';
import type { DeviceAction, DeviceCapability, Scope, Store } from '@hearth/store';
import { z } from 'zod';
import { capabilityCatalog } from './capabilities.js';
import type { ToolContext, ToolDef } from './tool.js';

/*
 * 动态设备工具（docs/STEWARD.md 第 4 节）：手机上报能力清单，主人授权后，服务端按清单生成工具。
 * 新增一种手机能力只改手机端：服务端、提示词都不用改。
 *
 * 执行：把调用写进设备指令队列 → 手机领取执行 → 回传结果。在等待时间内拿到结果就直接返回给管家；
 * 超时则告诉管家“已交给手机，结果稍后会以观察的形式出现”。
 */

/** 工具名：device_<能力>_<动作>，只含小写字母、数字、下划线。 */
export function deviceToolName(capability: string, action: string): string {
  return `device_${capability}_${action}`
    .toLowerCase()
    .replace(/[^a-z0-9_]/g, '_')
    .slice(0, 64);
}

/** JSON Schema（object）→ zod 原始形状。只支持常见类型；不认识的类型按任意值处理。导出供测试。 */
export function schemaToShape(schema: Record<string, unknown>): z.ZodRawShape {
  const props = (schema['properties'] ?? {}) as Record<string, Record<string, unknown>>;
  const required = new Set(
    Array.isArray(schema['required']) ? (schema['required'] as string[]) : [],
  );
  const shape: z.ZodRawShape = {};
  for (const [key, p] of Object.entries(props)) {
    let t: z.ZodTypeAny;
    switch (p['type']) {
      case 'string':
        t =
          Array.isArray(p['enum']) && p['enum'].length > 0
            ? z.enum(p['enum'] as [string, ...string[]])
            : z.string().max(4000);
        break;
      case 'integer':
        t = z.number().int();
        break;
      case 'number':
        t = z.number();
        break;
      case 'boolean':
        t = z.boolean();
        break;
      case 'array':
        t = z.array(z.unknown()).max(100);
        break;
      default:
        t = z.unknown();
    }
    if (typeof p['description'] === 'string') t = t.describe(p['description']);
    shape[key] = required.has(key) ? t : t.optional();
  }
  return shape;
}

export interface DeviceToolDeps {
  store: Store;
  /** 等待手机回传的最长时间 */
  waitMs?: number;
  /** 轮询间隔（测试时调小） */
  pollMs?: number;
}

function actionTool(cap: DeviceCapability, action: DeviceAction, deps: DeviceToolDeps): ToolDef {
  const name = deviceToolName(cap.id, action.name);
  return {
    name,
    title: `${cap.title} · ${action.name}`,
    description: `【手机能力：${cap.title}】${action.description}`,
    domain: `device.${cap.id}`,
    // external：影响他人或家庭之外，由授权规则要求确认；write 默认可撤销
    risk: action.risk === 'read' ? 'read' : 'write',
    external: action.risk === 'external',
    reversible: action.risk !== 'external',
    input: schemaToShape(action.params),
    preview: (args) =>
      `在手机上执行「${cap.title}」：${action.description}（${JSON.stringify(args).slice(0, 200)}）`,
    async run(args, ctx: ToolContext) {
      const scope: Scope = { householdId: ctx.householdId, memberId: ctx.memberId };
      // 执行前再确认一次授权：主人可能刚刚关掉
      const view = capabilityCatalog(deps.store, scope).find((c) => c.id === cap.id);
      if (view?.state !== 'enabled') {
        throw new HearthError('capability_disabled', `主人没有开启「${cap.title}」，不能使用`, 403);
      }
      const cmd = deps.store.deviceCommands.enqueue(scope, {
        capability: cap.id,
        action: action.name,
        args: args as Record<string, unknown>,
      });
      const deadline = Date.now() + (deps.waitMs ?? 20_000);
      while (Date.now() < deadline) {
        await new Promise((r) => setTimeout(r, deps.pollMs ?? 500));
        const c = deps.store.deviceCommands.get(cmd.id);
        if (c?.result) {
          if (!c.result.ok)
            throw new HearthError('device_failed', `手机执行失败：${c.result.text}`, 422);
          return { text: c.result.text, data: { commandId: cmd.id } };
        }
        if (c?.status === 'expired') break;
      }
      return {
        text: `已交给手机执行（${cap.title}），手机暂时没有回应（可能在后台）。结果会在稍后以观察的形式出现，不要重复调用。`,
        data: { commandId: cmd.id, pending: true },
      };
    },
  };
}

/** 当前成员已开启的手机能力生成的工具。 */
export function deviceTools(scope: Scope, deps: DeviceToolDeps): ToolDef[] {
  const out: ToolDef[] = [];
  for (const c of capabilityCatalog(deps.store, scope)) {
    if (c.state !== 'enabled' || c.origin !== 'device') continue;
    const cap = deps.store.deviceManifests.forMember(scope).find((x) => x.id === c.id);
    if (!cap) continue;
    for (const a of cap.actions) out.push(actionTool(cap, a, deps));
  }
  return out;
}
