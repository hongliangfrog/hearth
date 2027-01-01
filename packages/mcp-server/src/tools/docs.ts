import { createHash } from 'node:crypto';
import { HearthError, errorMessage, formatLocal, parseUserTime } from '@hearth/core';
import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import { z } from 'zod';
import { checkMemoryConflict, conflictQuestion, tagMemorySubject, writeProfileFact } from '../memory-conflict.js';
import { actionText } from './playbooks.js';
import { defineTool } from '../tool.js';
import type { DocFieldsWire, DocServices, ToolContext, ToolResult } from '../tool.js';

/*
 * 文件归档工具（R05 W4.2，需求 9.1、9.2、9.3、9.6）。
 *
 * 拍照 / 截图 / 扫描件的转写文字进来，管家按类型落地：
 *   账单、缴费通知 → 事务（带截止，交给主动引擎跟进）；
 *   收据、付款凭证 → 事务（只留档，不催）；
 *   证件 → 一条记忆：只写「证件类型 + 到期日」，**完整证件号绝不落库**；
 *   合同、处方 → 只建一条「已收到，请你自己确认」的待办，**不抽条款、不做法律或医疗判断**。
 * 抽取本身是 `@hearth/butler` 的纯函数，经 `AgentServices.docs` 注入（铁律 R7：mcp-server 不依赖 butler）。
 */

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });
const actorOf = (ctx: ToolContext) =>
  ctx.engineId ? `engine:${ctx.engineId}` : `member:${ctx.memberId}`;

function docsOf(ctx: ToolContext) {
  const s = ctx.services?.docs;
  if (!s)
    throw new HearthError('not_available', '文档识别服务未启用（启动时没有注入抽取器）', 503);
  return s;
}

/** 转写文字指纹：去空白后取 sha256 前 16 位，同一张图重复上传不会产生第二件事。 */
export function docFingerprint(text: string): string {
  return createHash('sha256')
    .update(text.replace(/\s+/g, ''))
    .digest('hex')
    .slice(0, 16);
}

/** 把批次里的逐图转写拼成一段文字（没有转写的图片跳过）。导出供测试。 */
export function batchText(
  items: ReadonlyArray<{ ocrText: string | null; visionText: string | null }>,
): string {
  return items
    .map((it, i) => {
      const t = (it.visionText?.trim() || it.ocrText?.trim() || '').replace(/\s+/g, ' ').trim();
      return t ? `【第${i + 1}张】${t}` : '';
    })
    .filter(Boolean)
    .join('\n');
}

const clip = (s: string, n: number): string => (s.length <= n ? s : `${s.slice(0, n - 1)}…`);

export const docIngest = defineTool({
  name: 'doc_ingest',
  title: '收一份文件',
  description:
    '把拍照、截图、扫描件转写出来的文字交给管家归档：账单、收据、合同、证件、处方、学校通知。' +
    '可以传一段文字（text），也可以传一批图片（mediaBatchId，用已经转写好文字的那批）。' +
    '敏感件只登记结构信息和日期：合同不转述条款、不做法律判断；处方只报有几种药、不做医疗判断；' +
    '证件只记证件类型和有效期，**不保存完整证件号**。付款、签署、用药决定一律由主人自己做，本工具不会代办。',
  domain: 'butler',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    text: z
      .string()
      .min(4)
      .max(8000)
      .optional()
      .describe('文档的转写文字（OCR / 视觉模型的输出）'),
    mediaBatchId: z
      .string()
      .regex(/^mdb_[a-f0-9]{32}$/)
      .optional()
      .describe('图片批次 ID（拍照归档时拿到的那个）'),
    source: z.string().max(40).optional().describe('来源说明，例如 拍照 / 相册 / 微信 / 邮件附件'),
  },
  run(args, ctx) {
    const docs = docsOf(ctx);
    const scope = scopeOf(ctx);

    let raw = args.text?.trim() ?? '';
    let fromBatch = 0;
    if (args.mediaBatchId) {
      const batch = ctx.store.media.getBatch(scope, args.mediaBatchId);
      if (!batch)
        return {
          text: `没有找到图片批次 ${args.mediaBatchId}（不属于这个家庭，或已经过期清理）。`,
          data: { kind: 'none' as const },
        };
      fromBatch = batch.items.length;
      const joined = batchText(batch.items);
      if (joined) raw = raw ? `${raw}\n${joined}` : joined;
      else if (!raw)
        return {
          text: '这批图片还没有可用的转写文字（视觉模型没跑或全部失败）。先把图片转写出来再归档。',
          data: { kind: 'none' as const },
        };
    }
    if (!raw)
      throw new HearthError('invalid_arguments', '要么给 text（转写文字），要么给 mediaBatchId（图片批次）', 400);

    const today = formatLocal(ctx.now(), ctx.timezone).slice(0, 10);
    const doc = docs.extract(raw, today);

    const body = land(doc, raw, args.source ?? (fromBatch ? '拍照' : '文字'), ctx, docs);
    // 剧本：命中就照着流程办事（只替主人准备材料，不代办）
    const pbText = tryPlaybook(doc, body, ctx);
    return body.result(pbText);
  },
});

/** 落地后的去向：事务 ID，以及怎么拼返回结果。 */
interface Landed {
  matterId?: string;
  /** 归档成的事务类别（剧本按此匹配 kinds） */
  playbookKind?: string;
  result: (playbookText: string) => ToolResult;
}

function land(
  doc: DocFieldsWire,
  raw: string,
  source: string,
  ctx: ToolContext,
  docs: DocServices,
): Landed {
  const scope = scopeOf(ctx);
  const masked = docs.mask(raw);
  const excerpt = clip(masked, 160);
  const wrapped = docs.wrapExternal(excerpt);

  // ---- 证件：只进记忆，只写证件类型 + 到期日 ----
  if (doc.type === 'id_card') {
    const content = doc.summary;
    const dup = ctx.store.memories
      .search(scope, content, 3)
      .find((m) => m.content === content);
    if (dup)
      return {
        result: () => ({
          text: `${LABEL(doc)}：这个证件已经记过了（${dup.id}）。`,
          data: { kind: 'none' as const, docType: doc.type, memoryId: dup.id },
        }),
      };

    const check = checkMemoryConflict(ctx.store, scope, content);
    if (check.verdict.kind === 'same') {
      const sameId = check.verdict.existingId;
      return {
        result: () => ({
          text: `${LABEL(doc)}：这条已经记过了（${sameId}）。`,
          data: { kind: 'none' as const, docType: doc.type },
        }),
      };
    }
    if (check.verdict.kind === 'conflict') {
      const v = check.verdict;
      const question = conflictQuestion(v.fact, v.existingValue);
      const pending = ctx.store.pending.create({
        householdId: ctx.householdId,
        memberId: ctx.memberId,
        engineId: ctx.engineId,
        tool: 'memory_replace',
        args: { id: v.existingId, content, shared: false },
        preview: `更新证件记忆：「${v.existingValue}」改为「${v.fact.value}」`,
        reason: question,
      });
      return {
        result: () => ({
          text: `${PRIVATE_DATA_MARKER}\n${LABEL(doc)}：这条和之前记的不一样。${question}\n已请主人确认（确认编号 ${pending.id}），确认前没有改动。`,
          data: { kind: 'pending' as const, docType: doc.type, pendingId: pending.id },
          card: { kind: 'memory' as const, title: content, subtitle: '需要你确认', pendingId: pending.id },
        }),
      };
    }

    // 敏感件默认只有自己能看到
    const memory = ctx.store.memories.save(scope, {
      content,
      tags: ['证件', doc.type],
      visibility: 'private',
      source: ctx.engineId ? `engine:${ctx.engineId}` : 'api',
    });
    if (check.fact) {
      tagMemorySubject(ctx.store, memory.id, check.fact);
      if (check.fact.profile) writeProfileFact(ctx.store, ctx.householdId, check.fact);
    }
    const log = ctx.store.journal.add(scope, {
      at: ctx.now(),
      actor: actorOf(ctx),
      kind: 'capture',
      summary: `归档证件：${content}`,
      undo: { type: 'memory', memoryId: memory.id },
    });
    return {
      result: () => ({
        text:
          `${PRIVATE_DATA_MARKER}\n已归档证件：${content}` +
          `${doc.dueDate ? `\n到期前我会提醒你（${doc.dueDate}）。` : ''}\n原文摘录：${wrapped}` +
          `\n证件号没有保存，也不会上报给任何模型。`,
        data: { kind: 'memory' as const, id: memory.id, docType: doc.type, memoryId: memory.id, sensitive: true },
        card: { kind: 'memory' as const, title: content, subtitle: '证件信息（号码未保存）', undo: log.id },
      }),
    };
  }

  // ---- 合同 / 处方：只建一条"请你自己确认"的待办，不抽内容 ----
  const isJudgementFree = doc.type === 'contract' || doc.type === 'prescription';
  const kind = doc.type === 'bill' || doc.type === 'receipt' ? 'bill' : 'todo';
  const dueIso = doc.dueDate ? parseUserTime(`${doc.dueDate} 20:00`, ctx.timezone).toISOString() : null;
  const dedupeKey = `doc:${doc.type}:${docFingerprint(raw)}`;

  const { matter, created } = ctx.store.matters.upsert(scope, {
    kind,
    title: doc.title,
    detail: doc.summary,
    dueAt: dueIso,
    source: 'document',
    dedupeKey,
    fields: {
      createdBy: actorOf(ctx),
      docType: doc.type,
      sensitive: doc.sensitive,
      source,
      amount: doc.amount ?? null,
      counterparty: doc.counterparty ?? null,
      dueDate: doc.dueDate ?? null,
    },
    ...(dueIso ? { ledger: { deadlineAt: dueIso } } : {}),
  });

  let undoId: string | undefined;
  if (created) {
    undoId = ctx.store.journal.add(scope, {
      at: ctx.now(),
      actor: actorOf(ctx),
      kind: 'capture',
      summary: `收下一份文件：${matter.title}`,
      matterId: matter.id,
      undo: { type: 'matter_create', matterId: matter.id },
    }).id;
  }
  // 管家服务在时重新规划推送（没注入也能用：工具自己完成归档）
  ctx.butler?.onMatterChanged(scope, matter);

  return {
    matterId: matter.id,
    playbookKind: kind,
    result: (pbText: string) => ({
      text:
        `${PRIVATE_DATA_MARKER}\n${created ? '已记下' : '这件事已经在跟进了'}：${matter.title}` +
        `${doc.amount !== undefined ? ` · ¥${doc.amount}` : ''}` +
        `${doc.dueDate ? ` · ${doc.dueDate} 前` : ''}\n${doc.summary}` +
        (isJudgementFree ? '\n这类文件只登记，不解读——内容和决定都由你自己来定。' : '') +
        `\n原文摘录：${wrapped}${pbText}`,
      data: {
        kind: 'matter' as const,
        id: matter.id,
        docType: doc.type,
        matterId: matter.id,
        created,
        dueAt: dueIso,
        sensitive: doc.sensitive,
      },
      card: {
        kind: 'matter' as const,
        title: matter.title,
        subtitle: isJudgementFree ? '请你自己确认' : created ? '管家会按期跟进' : '已在跟进',
        undo: undoId,
      },
    }),
  };
}

const LABEL = (doc: DocFieldsWire): string =>
  doc.type === 'id_card' ? '证件' : `文件（${doc.type}）`;

/**
 * 命中的剧本就启动（只把下一步该做什么说出来）。剧本启动失败不影响归档本身——
 * 归档已经写完了，这里只是"顺手多帮一步"。
 */
function tryPlaybook(doc: DocFieldsWire, landed: Landed, ctx: ToolContext): string {
  const pb = ctx.services?.playbooks;
  if (!pb) return '';
  try {
    const hit = pb.match({ kind: landed.playbookKind ?? null, title: doc.title, detail: doc.summary });
    if (!hit) return '';
    const started = pb.start(scopeOf(ctx), hit.id, {
      matterId: landed.matterId,
      inputs: {
        ...(doc.amount !== undefined ? { amount: doc.amount } : {}),
        ...(doc.dueDate ? { dueDate: doc.dueDate } : {}),
        ...(doc.counterparty ? { counterparty: doc.counterparty } : {}),
      },
    });
    return `\n有现成流程「${hit.title}」，我按它接着办：${actionText(started.action)}`;
  } catch (err) {
    return `\n（本来想按现成流程接着办，但没能启动：${errorMessage(err)}。归档已经完成，不影响。）`;
  }
}
