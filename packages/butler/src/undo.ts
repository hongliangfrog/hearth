import type { Matter, Scope, Store } from '@hearth/store';

/*
 * 撤销管家的自动动作（docs/CAPABILITY_GAPS.md 10）：每条可撤销的日志只能撤销一次。
 * 撤销本身不写新日志（原日志标记为已撤销，界面显示删除线）。
 */

export type UndoResult =
  | { ok: true; summary: string }
  | { ok: false; reason: 'not_found' | 'not_undoable' | 'already_undone' | 'target_missing' };

export function undoJournalEntry(
  store: Store,
  scope: Scope,
  id: string,
  hooks: { onMatterReopened?: (scope: Scope, matter: Matter) => void } = {},
): UndoResult {
  const entry = store.journal.get(scope, id);
  if (!entry) return { ok: false, reason: 'not_found' };
  if (entry.undoneAt) return { ok: false, reason: 'already_undone' };
  const undo = entry.undo;
  if (!undo) return { ok: false, reason: 'not_undoable' };

  return store.db.transaction((): UndoResult => {
    let summary: string;
    switch (undo.type) {
      case 'txn': {
        if (!store.finance.delete(scope, undo.txnId))
          return { ok: false, reason: 'target_missing' };
        summary = `已删除这笔记账`;
        break;
      }
      case 'matter_close': {
        const m = store.matters.setStatus(scope, undo.matterId, 'open');
        if (!m) return { ok: false, reason: 'target_missing' };
        // 重新排推送计划（在事务外也可以，这里失败不影响撤销）
        try {
          hooks.onMatterReopened?.(scope, m);
        } catch {
          /* 推送计划下一轮调度会补上 */
        }
        summary = `已重新打开：${m.title}`;
        break;
      }
      case 'matter_create': {
        const m = store.matters.setStatus(scope, undo.matterId, 'dismissed');
        if (!m) return { ok: false, reason: 'target_missing' };
        store.nudges.cancelForMatter(undo.matterId);
        summary = `已收起：${m.title}`;
        break;
      }
      case 'matter_ledger': {
        // 恢复推进前的账本字段（交接、等外部、要决定）。phase 必须是合法值，坏数据跳过该字段。
        const before = undo.before as Record<string, string | null>;
        const patch: Record<string, string | null> = {};
        for (const [key, value] of Object.entries(before)) {
          if (
            key === 'phase' &&
            value !== null &&
            value !== 'active' &&
            value !== 'decide' &&
            value !== 'waiting' &&
            value !== 'paused'
          )
            continue;
          patch[key] = value;
        }
        const m = store.matters.patchLedger(scope, undo.matterId, patch);
        if (!m) return { ok: false, reason: 'target_missing' };
        if (m.phase === 'decide') store.nudges.cancelForMatter(undo.matterId);
        summary = `已撤销推进：${m.title}`;
        break;
      }
      case 'memory': {
        if (!store.memories.delete(scope, undo.memoryId))
          return { ok: false, reason: 'target_missing' };
        summary = '已忘掉这条记忆';
        break;
      }
      case 'fact_patch': {
        // 恢复纠正前的快照（title/到期日/属性/置信度/核对时间/状态）
        const f = store.facts.update(scope, undo.factId, undo.before);
        if (!f) return { ok: false, reason: 'target_missing' };
        summary = `已恢复账本：${f.title}`;
        break;
      }
      case 'reminder': {
        const r = store.reminders.update(scope, undo.reminderId, { status: 'cancelled' });
        if (!r) return { ok: false, reason: 'target_missing' };
        summary = `已取消提醒：${r.title}`;
        break;
      }
    }
    if (!store.journal.markUndone(scope, id)) return { ok: false, reason: 'already_undone' };
    return { ok: true, summary };
  })();
}
