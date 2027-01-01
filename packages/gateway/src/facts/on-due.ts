import type { Fact, Scope, Store } from '@hearth/store';

/*
 * E3-13 截止联动（EVOLUTION_DESIGN §4.4）：证件 expires_at / 承诺 due_at 写入或变化时，
 * 生成或更新一个挂在事实实体上的事务，并写 deadlineAt——复用截止兜底、镜像闹钟和提醒事件。
 * 证件到期提前 90 天开事务：还早的不开（开了也只是提前 3 个月的噪音），到窗口内的开。
 */
export const DUE_LEAD_MS = 90 * 86_400_000;

export function linkDueMatter(
  store: Store,
  scope: Scope,
  fact: Fact,
  now: Date,
  leadMs = DUE_LEAD_MS,
): { linked: boolean; matterId?: string } {
  if (!fact.dueAt) return { linked: false };
  const due = Date.parse(fact.dueAt);
  if (Number.isNaN(due)) return { linked: false };
  if (due - now.getTime() > leadMs) return { linked: false };
  const isDoc = fact.kind === 'asset_doc';
  const { matter, created } = store.matters.upsert(scope, {
    kind: isDoc ? 'bill' : 'todo',
    title: isDoc ? `${fact.title} 到期` : fact.title,
    detail: isDoc ? '证件 / 保单快到期了，提前办续办' : null,
    dueAt: fact.dueAt,
    fields: { factId: fact.id },
    dedupeKey: `fact:${fact.id}`,
    source: 'fact',
    ledger: { deadlineAt: fact.dueAt },
  });
  // upsert 合并时 ledger 只补空不覆盖：到期日变了要让截止跟着走
  if (!created && matter.deadlineAt !== fact.dueAt) {
    store.matters.patchLedger(scope, matter.id, { deadlineAt: fact.dueAt });
  }
  store.db
    .prepare('UPDATE matter SET fact_kind = ?, fact_id = ? WHERE id = ?')
    .run(fact.kind, fact.id, matter.id);
  return { linked: true, matterId: matter.id };
}
