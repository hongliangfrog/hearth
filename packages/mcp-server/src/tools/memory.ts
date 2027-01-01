import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import { z } from 'zod';
import {
  checkMemoryConflict,
  conflictQuestion,
  extractFacts,
  tagMemorySubject,
  writeProfileFact,
} from '../memory-conflict.js';
import { defineTool } from '../tool.js';

/**
 * 冲突确认通过后的替换：用新内容覆盖旧记忆（同一 ID，保留创建时间）。
 * 只能由"确认请求"触发，模型不会直接看到它（risk 为 write 且需要确认的参数在 pending 里固定）。
 */
export const memoryReplace = defineTool({
  name: 'memory_replace',
  title: '更正一条记忆',
  description: '用新的内容替换一条已有的记忆。只在主人确认了“以新的为准”之后使用；一般不要主动调用。',
  domain: 'memory',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    id: z.string().regex(/^mem_[a-f0-9]{32}$/),
    content: z.string().min(2).max(500),
    tags: z.array(z.string().max(20)).max(5).optional(),
    shared: z.boolean().optional(),
  },
  preview: (args) => `更新记忆 ${args.id}：${args.content}`,
  run(args, ctx) {
    const scope = { householdId: ctx.householdId, memberId: ctx.memberId };
    const updated = ctx.store.memories.update(scope, args.id, {
      content: args.content,
      tags: args.tags,
      visibility: args.shared === undefined ? undefined : args.shared ? 'household' : 'private',
    });
    if (!updated) return { text: `没有找到可更新的记忆 ${args.id}（只能更新自己创建的记忆）。` };
    const fact = extractFacts(args.content)[0];
    if (fact) {
      tagMemorySubject(ctx.store, updated.id, fact);
      if (fact.profile) writeProfileFact(ctx.store, ctx.householdId, fact);
    }
    const log = ctx.store.journal.add(scope, {
      at: ctx.now(),
      actor: ctx.engineId ? `engine:${ctx.engineId}` : `member:${ctx.memberId}`,
      kind: 'capture',
      summary: `更正记忆：${updated.content}`,
    });
    return {
      text: `已更新：${updated.content}（${updated.id}）`,
      data: updated,
      card: { kind: 'memory', title: updated.content, subtitle: '已更正', undo: log.id },
    };
  },
});

export const memorySave = defineTool({
  name: 'memory_save',
  title: '记住一条信息',
  description:
    '把关于用户或家庭的事实、偏好、习惯、重要信息长期保存到 Hearth。' +
    '用户说“记住……”，或者对话中出现以后会用到的稳定信息（如过敏、生日、常用联系人、户号）时调用。' +
    '只记录已经确定的事实。不要把用户问你的问题本身、或还没得到答复的话题当作记忆保存（例如用户问“我对什么过敏”，不要存“主人对什么过敏”）。' +
    '更正一条已有的记忆时用 memory_replace，不要再另存一条否定旧值的记忆。' +
    '每条只记一件事，用第三人称完整陈述，例如“老婆对芒果过敏”。不要保存密码、验证码、完整证件号或银行卡号。',
  domain: 'memory',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    content: z.string().min(2).max(500).describe('要记住的内容，一条一件事'),
    tags: z.array(z.string().max(20)).max(5).optional().describe('分类标签，例如 健康、家人、偏好'),
    shared: z.boolean().optional().describe('是否为家庭共享信息（家人也能看到）。默认仅自己可见'),
  },
  run(args, ctx) {
    const scope = { householdId: ctx.householdId, memberId: ctx.memberId };
    const existing = ctx.store.memories
      .search(scope, args.content, 3)
      .find((m) => m.content === args.content.trim());
    if (existing) {
      return { text: `这条信息已经记过了（${existing.id}）。`, data: existing };
    }

    // 冲突检测（需求 6.2）：同一个人同一个属性已有不同的值，不直接覆盖，交给主人确认
    const check = checkMemoryConflict(ctx.store, scope, args.content);
    if (check.verdict.kind === 'same') {
      return { text: `这条信息已经记过了（${check.verdict.existingId}）。` };
    }
    if (check.verdict.kind === 'conflict') {
      const v = check.verdict;
      const question = conflictQuestion(v.fact, v.existingValue);
      const pending = ctx.store.pending.create({
        householdId: ctx.householdId,
        memberId: ctx.memberId,
        engineId: ctx.engineId,
        tool: 'memory_replace',
        args: { id: v.existingId, content: args.content, tags: args.tags, shared: args.shared },
        preview: `更新记忆：${v.fact.subject}的${v.fact.attribute} 由「${v.existingValue}」改为「${v.fact.value}」`,
        reason: question,
      });
      return {
        text: `这条和之前记的不一样。${question}\n已请主人确认（确认编号 ${pending.id}），确认前没有改动。不要重复调用本工具。`,
        card: {
          kind: 'pending',
          title: `${v.fact.subject}的${v.fact.attribute}：「${v.existingValue}」还是「${v.fact.value}」？`,
          subtitle: '需要你确认',
          pendingId: pending.id,
        },
      };
    }

    const memory = ctx.store.memories.save(scope, {
      content: args.content,
      tags: args.tags,
      visibility: args.shared ? 'household' : 'private',
      source: ctx.engineId ? `engine:${ctx.engineId}` : 'api',
    });
    // 标上主语 / 属性，之后的新记忆据此检测冲突；档案类事实同时写入家庭档案
    if (check.fact) {
      tagMemorySubject(ctx.store, memory.id, check.fact);
      if (check.fact.profile) writeProfileFact(ctx.store, ctx.householdId, check.fact);
    }
    // 记进管家日志，主人在“管家做了什么”里可以一键撤销（忘掉）
    const log = ctx.store.journal.add(scope, {
      at: ctx.now(),
      actor: ctx.engineId ? `engine:${ctx.engineId}` : `member:${ctx.memberId}`,
      kind: 'capture',
      summary: `记住：${memory.content}`,
      undo: { type: 'memory', memoryId: memory.id },
    });
    // 语义向量：后台计算，不阻塞回复；失败时由定时补建兜底
    const emb = ctx.embeddings;
    if (emb) {
      const text = [memory.content, ...memory.tags].join(' ');
      void emb
        .embed(text, scope)
        .then((v) => v && ctx.store.memories.setEmbedding(memory.id, emb.model, v))
        .catch(() => undefined);
    }
    return {
      text: `已记住：${memory.content}（${memory.id}）`,
      data: memory,
      card: {
        kind: 'memory',
        title: memory.content,
        subtitle: memory.visibility === 'household' ? '家人都能看到' : '只有你能看到',
        undo: log.id,
      },
    };
  },
});

export const memorySearch = defineTool({
  name: 'memory_search',
  title: '检索记忆',
  description:
    '检索 Hearth 中保存的关于用户和家庭的信息。回答涉及用户个人情况、家人、偏好、过往约定的问题前，先调用本工具。' +
    '关键词越具体越好，可以用空格分隔多个关键词。',
  domain: 'memory',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    query: z.string().max(200).describe('检索关键词；为空时返回最近的记忆'),
    limit: z.number().int().min(1).max(20).optional().describe('最多返回条数，默认 8'),
  },
  async run(args, ctx) {
    const scope = { householdId: ctx.householdId, memberId: ctx.memberId };
    const limit = args.limit ?? 8;
    // 有向量服务时混合检索（换个说法也能找到），否则关键词检索
    const vector =
      ctx.embeddings && args.query.trim()
        ? await ctx.embeddings.embed(args.query, scope)
        : undefined;
    const results = ctx.embeddings
      ? ctx.store.memories.searchHybrid(scope, args.query, vector, ctx.embeddings.model, limit)
      : ctx.store.memories.search(scope, args.query, limit);
    if (results.length === 0)
      return { text: `${PRIVATE_DATA_MARKER}\n没有找到相关记忆。`, data: [] };
    const lines = results.map(
      (m) => `- [${m.id}] ${m.content}${m.tags.length ? `（${m.tags.join('、')}）` : ''}`,
    );
    return {
      text: `${PRIVATE_DATA_MARKER}\n找到 ${results.length} 条相关记忆：\n${lines.join('\n')}`,
      data: results,
    };
  },
});

export const memoryDelete = defineTool({
  name: 'memory_delete',
  title: '删除一条记忆',
  description:
    '删除一条已保存的记忆。用户说“忘掉……”时，先用 memory_search 找到对应条目的 ID，再调用本工具。',
  domain: 'memory',
  risk: 'destructive',
  external: false,
  reversible: false,
  input: {
    id: z
      .string()
      .regex(/^mem_[a-f0-9]{32}$/)
      .describe('记忆 ID，形如 mem_xxx'),
  },
  preview(args, ctx) {
    const m = ctx.store.memories.get(
      { householdId: ctx.householdId, memberId: ctx.memberId },
      args.id,
    );
    return m ? `删除记忆：“${m.content}”` : `删除记忆 ${args.id}（未找到该条目）`;
  },
  run(args, ctx) {
    const ok = ctx.store.memories.delete(
      { householdId: ctx.householdId, memberId: ctx.memberId },
      args.id,
    );
    return ok
      ? { text: `已删除记忆 ${args.id}。` }
      : { text: `没有找到可删除的记忆 ${args.id}（只能删除自己创建的记忆）。` };
  },
});
