import type { Scope } from '@hearth/store';
import type { ToolContext, ToolDef, ToolResult, VerifyOutcome } from './tool.js';

/*
 * 写后回读校验（需求 11.1）。
 *
 * 工具 run() 返回"成功"只代表代码没抛错；这里再到存储里确认一次"行真的在、关键字段对得上"。
 * 覆盖：提醒、事务、记账、记忆、设备日历。登记表集中在这里，避免逐个改工具文件；
 * 工具自己声明了 verify 时优先使用工具自己的。
 */

type Verifier = (
  args: Record<string, unknown>,
  result: ToolResult,
  ctx: ToolContext,
) => VerifyOutcome;

const scopeOf = (ctx: ToolContext): Scope => ({ householdId: ctx.householdId, memberId: ctx.memberId });

const SKIP: VerifyOutcome = { ok: true, skipped: true };
const OK: VerifyOutcome = { ok: true };
const fail = (reason: string): VerifyOutcome => ({ ok: false, reason });

/** 结果 data 里取 id（写入型工具都把新建 / 更新后的行放在 data 里）。 */
function dataId(result: ToolResult): string | undefined {
  const d = result.data;
  if (d && typeof d === 'object' && 'id' in d && typeof (d as { id: unknown }).id === 'string') {
    return (d as { id: string }).id;
  }
  return undefined;
}

export const WRITE_VERIFIERS: Readonly<Record<string, Verifier>> = {
  // ---- 提醒 ----
  reminder_create(_args, result, ctx) {
    const id = dataId(result);
    if (!id) return SKIP;
    const row = ctx.store.reminders.get(scopeOf(ctx), id);
    if (!row) return fail('提醒没有写入');
    if (row.status !== 'active') return fail('提醒状态不对');
    return OK;
  },
  reminder_update(args, result, ctx) {
    const id = dataId(result);
    if (!id) return SKIP;
    const row = ctx.store.reminders.get(scopeOf(ctx), id);
    if (!row) return fail('提醒更新后找不到');
    if (typeof args['title'] === 'string' && row.title !== args['title'].trim()) return fail('提醒标题没有更新');
    if (args['done'] === true && row.status !== 'done') return fail('提醒没有被标记为完成');
    return OK;
  },
  reminder_delete(args, result, ctx) {
    if (!/已删除/.test(result.text)) return SKIP;
    const id = String(args['id'] ?? '');
    return ctx.store.reminders.get(scopeOf(ctx), id) ? fail('提醒仍然存在') : OK;
  },
  family_remind(_args, result, ctx) {
    const id = dataId(result);
    if (!id) return SKIP;
    const target = (result.data as { ownerMemberId?: string }).ownerMemberId;
    if (!target) return SKIP;
    return ctx.store.reminders.get({ householdId: ctx.householdId, memberId: target }, id)
      ? OK
      : fail('给家人的提醒没有写入');
  },

  // ---- 事务 ----
  matter_create(_args, result, ctx) {
    const id = dataId(result);
    if (!id) return SKIP;
    return ctx.store.matters.get(scopeOf(ctx), id) ? OK : fail('事务没有写入');
  },
  matter_update(args, result, ctx) {
    const id = dataId(result) ?? (typeof args['id'] === 'string' ? args['id'] : undefined);
    if (!id || /没有找到/.test(result.text)) return SKIP;
    return ctx.store.matters.get(scopeOf(ctx), id) ? OK : fail('事务更新后找不到');
  },
  matter_step(args, result, ctx) {
    if (/没有找到|不存在/.test(result.text)) return SKIP;
    const id = typeof args['id'] === 'string' ? args['id'] : typeof args['matterId'] === 'string' ? args['matterId'] : undefined;
    if (!id) return SKIP;
    return ctx.store.matters.get(scopeOf(ctx), id) ? OK : fail('事务步骤更新后找不到事务');
  },
  matter_handoff(_args, result, ctx) {
    const id = dataId(result);
    if (!id) return SKIP;
    const m = ctx.store.matters.get(scopeOf(ctx), id);
    return m ? OK : fail('交接的事务没有写入');
  },

  // ---- 记忆 ----
  memory_save(args, result, ctx) {
    const id = dataId(result);
    if (!id) return SKIP;
    const row = ctx.store.memories.get(scopeOf(ctx), id);
    if (!row) return fail('记忆没有写入');
    const content = typeof args['content'] === 'string' ? args['content'].trim() : undefined;
    if (content && row.content !== content) return fail('记忆内容和写入的不一致');
    return OK;
  },
  memory_replace(args, result, ctx) {
    const id = dataId(result);
    if (!id) return SKIP;
    const row = ctx.store.memories.get(scopeOf(ctx), id);
    const content = typeof args['content'] === 'string' ? args['content'].trim() : undefined;
    if (!row) return fail('更正后的记忆找不到');
    return content && row.content !== content ? fail('记忆没有被更正') : OK;
  },
  memory_delete(args, result, ctx) {
    if (!/已删除|已忘/.test(result.text)) return SKIP;
    const id = String(args['id'] ?? '');
    return ctx.store.memories.get(scopeOf(ctx), id) ? fail('记忆仍然存在') : OK;
  },

  // ---- 剧本（R05 W3.3）----
  playbook_start(_args, result, ctx) {
    const runId = (result.data as { runId?: unknown } | undefined)?.runId;
    if (typeof runId !== 'string' || !runId) return SKIP;
    return ctx.store.playbooks.getRun(runId) ? OK : fail('剧本运行没有写入');
  },
  playbook_answer(args, result, ctx) {
    if (!/记下了/.test(result.text)) return SKIP;
    const runId = typeof args['runId'] === 'string' ? args['runId'] : undefined;
    if (!runId) return SKIP;
    return ctx.store.playbooks.getRun(runId) ? OK : fail('剧本运行找不到了');
  },
  playbook_step_done(args, result, ctx) {
    if (/完成|走完/.test(result.text) === false) return SKIP;
    const runId = typeof args['runId'] === 'string' ? args['runId'] : undefined;
    if (!runId) return SKIP;
    return ctx.store.playbooks.getRun(runId) ? OK : fail('剧本运行找不到了');
  },

  // ---- 文件归档（R05 W4.2）----
  doc_ingest(_args, result, ctx) {
    const d = result.data as { kind?: unknown; id?: unknown } | undefined;
    // 没落库的几种分支（批次不存在、已经记过、转成待确认）里没有 id：核对跳过
    if (!d || typeof d.id !== 'string') return SKIP;
    if (d.kind === 'matter') return ctx.store.matters.get(scopeOf(ctx), d.id) ? OK : fail('文档事务没有写入');
    if (d.kind === 'memory') return ctx.store.memories.get(scopeOf(ctx), d.id) ? OK : fail('证件信息没有写入');
    return SKIP;
  },

  // ---- 日历 / 设备 ----
  device_calendar_write(_args, result, _ctx) {
    // 设备日历由手机执行、经指令队列回传结果；这里只核对"已入队或已回传"
    return /已入队|已写入|已添加|已创建/.test(result.text) ? OK : SKIP;
  },
};

/** 工具自己的 verify 优先，其次集中登记表；都没有则不校验。 */
export function verifierFor(tool: Pick<ToolDef, 'name' | 'verify'>): Verifier | undefined {
  if (tool.verify) return tool.verify as unknown as Verifier;
  return WRITE_VERIFIERS[tool.name];
}

/**
 * 执行回读。校验函数自己抛错时按"无法核对"放行（不因校验器 bug 让正常写入变失败），
 * 但会在返回里标记，供审计记录。
 */
export async function verifyWrite(
  tool: Pick<ToolDef, 'name' | 'risk' | 'verify'>,
  args: Record<string, unknown>,
  result: ToolResult,
  ctx: ToolContext,
): Promise<VerifyOutcome & { error?: string }> {
  if (tool.risk === 'read') return SKIP;
  const v = verifierFor(tool);
  if (!v) return SKIP;
  try {
    return await v(args, result, ctx);
  } catch (err) {
    return { ok: true, skipped: true, error: err instanceof Error ? err.message : String(err) };
  }
}
