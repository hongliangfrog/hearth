import { newId, nowIso } from '@hearth/core';
import type { Visibility } from '@hearth/core';
import type { Db } from '../db.js';

export interface Memory {
  id: string;
  ownerMemberId: string;
  visibility: Visibility;
  content: string;
  tags: string[];
  source: string;
  createdAt: string;
  updatedAt: string;
}

interface MemoryRow {
  id: string;
  owner_member_id: string;
  visibility: Visibility;
  content: string;
  tags: string;
  source: string;
  created_at: string;
  updated_at: string;
}

const toMemory = (r: MemoryRow): Memory => ({
  id: r.id,
  ownerMemberId: r.owner_member_id,
  visibility: r.visibility,
  content: r.content,
  tags: r.tags === '' ? [] : r.tags.split(','),
  source: r.source,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

/** 访问范围：只能看到自己的记忆，以及家庭共享的记忆。 */
export interface Scope {
  householdId: string;
  memberId: string;
}

const VISIBLE = `m.household_id = @householdId AND (m.owner_member_id = @memberId OR m.visibility = 'household')`;
const COLUMNS =
  'm.id, m.owner_member_id, m.visibility, m.content, m.tags, m.source, m.created_at, m.updated_at';

export class MemoryRepo {
  constructor(private readonly db: Db) {}

  save(
    scope: Scope,
    input: { content: string; tags?: string[]; visibility?: Visibility; source?: string },
  ): Memory {
    const now = nowIso();
    const row: MemoryRow = {
      id: newId('mem'),
      owner_member_id: scope.memberId,
      visibility: input.visibility ?? 'private',
      content: input.content.trim(),
      tags: normalizeTags(input.tags),
      source: input.source ?? 'conversation',
      created_at: now,
      updated_at: now,
    };
    this.db
      .prepare(
        `INSERT INTO memory (id, household_id, owner_member_id, visibility, content, tags, source, created_at, updated_at)
         VALUES (@id, @household_id, @owner_member_id, @visibility, @content, @tags, @source, @created_at, @updated_at)`,
      )
      .run({ ...row, household_id: scope.householdId });
    return toMemory(row);
  }

  /**
   * 检索记忆。
   * - 查询扩展为原词 + 同义词 + 中文二元组，LIKE 召回后按加权命中得分排序（见 expandQuery）；
   * - 查询为空：返回最近更新的记忆。
   */
  search(scope: Scope, query: string, limit = 10): Memory[] {
    const q = query.trim();
    // 只传语句中用到的命名参数
    const params = { householdId: scope.householdId, memberId: scope.memberId, limit };
    if (q === '') {
      return this.db
        .prepare<
          typeof params,
          MemoryRow
        >(`SELECT ${COLUMNS} FROM memory m WHERE ${VISIBLE} ORDER BY m.updated_at DESC LIMIT @limit`)
        .all(params)
        .map(toMemory);
    }

    // 查询扩展：原词（权重 3）+ 同义词（权重 2）+ 中文二元组（权重 1），按命中得分排序。
    // 家庭记忆量级为千条以内，LIKE 召回 + 内存打分足够，且不依赖模型。
    const weighted = expandQuery(q);
    if (weighted.length === 0) return [];
    const likes = weighted.map(
      (_t, i) => `(m.content LIKE @t${i} ESCAPE '\\' OR m.tags LIKE @t${i} ESCAPE '\\')`,
    );
    const likeParams: Record<string, string> = {};
    weighted.forEach((t, i) => {
      likeParams[`t${i}`] = `%${t.term.replace(/[\\%_]/g, (c) => `\\${c}`)}%`;
    });
    const rows = this.db
      .prepare<
        Record<string, unknown>,
        MemoryRow
      >(`SELECT ${COLUMNS} FROM memory m WHERE ${VISIBLE} AND (${likes.join(' OR ')}) ORDER BY m.updated_at DESC LIMIT 300`)
      .all({ householdId: scope.householdId, memberId: scope.memberId, ...likeParams });
    return rows
      .map((r) => {
        const text = `${r.content} ${r.tags}`.toLowerCase();
        const score = weighted.reduce((s, t) => (text.includes(t.term) ? s + t.weight : s), 0);
        return { r, score };
      })
      .filter((x) => x.score > 0)
      .sort((a, b) => b.score - a.score || b.r.updated_at.localeCompare(a.r.updated_at))
      .slice(0, limit)
      .map((x) => toMemory(x.r));
  }

  get(scope: Scope, id: string): Memory | undefined {
    const row = this.db
      .prepare<
        Scope & { id: string },
        MemoryRow
      >(`SELECT ${COLUMNS} FROM memory m WHERE m.id = @id AND ${VISIBLE}`)
      .get({ ...scope, id });
    return row ? toMemory(row) : undefined;
  }

  /** 编辑：只能改自己创建的。内容变化时删除旧向量（后台补建）。 */
  update(
    scope: Scope,
    id: string,
    patch: { content?: string; tags?: string[]; visibility?: Visibility },
  ): Memory | undefined {
    const current = this.get(scope, id);
    if (!current || current.ownerMemberId !== scope.memberId) return undefined;
    const content = patch.content?.trim() ?? current.content;
    const tags = patch.tags ? normalizeTags(patch.tags) : current.tags.join(',');
    const visibility = patch.visibility ?? current.visibility;
    const now = nowIso();
    this.db.transaction(() => {
      this.db
        .prepare(
          'UPDATE memory SET content = ?, tags = ?, visibility = ?, updated_at = ? WHERE id = ? AND household_id = ? AND owner_member_id = ?',
        )
        .run(content, tags, visibility, now, id, scope.householdId, scope.memberId);
      if (content !== current.content || tags !== current.tags.join(',')) {
        this.db.prepare('DELETE FROM memory_embedding WHERE memory_id = ?').run(id);
      }
    })();
    return this.get(scope, id);
  }

  // ---------------- 语义检索（docs/PRODUCT_BACKLOG.md 3C.1） ----------------

  /** 写入或更新一条记忆的向量。 */
  setEmbedding(memoryId: string, model: string, vector: number[]): void {
    this.db
      .prepare(
        `INSERT INTO memory_embedding (memory_id, model, vector_json, created_at) VALUES (?, ?, ?, ?)
         ON CONFLICT(memory_id) DO UPDATE SET model = excluded.model, vector_json = excluded.vector_json, created_at = excluded.created_at`,
      )
      .run(memoryId, model, JSON.stringify(vector.map((x) => Math.round(x * 1e5) / 1e5)), nowIso());
  }

  /** 还没有向量（或向量来自别的模型）的记忆，用于后台补建。 */
  missingEmbeddings(
    model: string,
    limit = 50,
  ): Array<{ id: string; content: string; tags: string }> {
    return this.db
      .prepare<[string, number], { id: string; content: string; tags: string }>(
        `SELECT m.id, m.content, m.tags FROM memory m LEFT JOIN memory_embedding e ON e.memory_id = m.id
         WHERE e.memory_id IS NULL OR e.model != ? ORDER BY m.updated_at DESC LIMIT ?`,
      )
      .all(model, limit);
  }

  /**
   * 混合检索：关键词得分（归一化）与向量相似度加权合并。
   * 没有查询向量或没有任何记忆向量时，退化为关键词检索。
   */
  searchHybrid(
    scope: Scope,
    query: string,
    queryVector: number[] | undefined,
    model: string,
    limit = 10,
  ): Memory[] {
    const keyword = this.search(scope, query, 50);
    if (!queryVector || query.trim() === '') return keyword.slice(0, limit);
    const rows = this.db
      .prepare<Record<string, unknown>, MemoryRow & { vector_json: string }>(
        `SELECT ${COLUMNS}, e.vector_json FROM memory m JOIN memory_embedding e ON e.memory_id = m.id
         WHERE ${VISIBLE} AND e.model = @model LIMIT 2000`,
      )
      .all({ householdId: scope.householdId, memberId: scope.memberId, model });
    if (rows.length === 0) return keyword.slice(0, limit);

    const scores = new Map<string, { memory: Memory; score: number }>();
    // 关键词：按名次给 0.3 ~ 0.1 的加分，保证原词命中的排在前面
    keyword.forEach((m, i) =>
      scores.set(m.id, { memory: m, score: 0.3 - (0.2 * i) / Math.max(1, keyword.length) }),
    );
    for (const r of rows) {
      const sim = cosine(queryVector, JSON.parse(r.vector_json) as number[]);
      if (sim < SEMANTIC_MIN) continue;
      const prev = scores.get(r.id);
      scores.set(r.id, { memory: prev?.memory ?? toMemory(r), score: (prev?.score ?? 0) + sim });
    }
    return [...scores.values()]
      .sort((a, b) => b.score - a.score)
      .slice(0, limit)
      .map((x) => x.memory);
  }

  /** 删除：只能删除自己创建的记忆（家庭共享记忆也只有创建者能删）。 */
  delete(scope: Scope, id: string): boolean {
    const r = this.db
      .prepare('DELETE FROM memory WHERE id = ? AND household_id = ? AND owner_member_id = ?')
      .run(id, scope.householdId, scope.memberId);
    return r.changes > 0;
  }
}

/**
 * 家庭场景常见的同义说法（同组互相扩展）。只收高频、歧义小的词；需要更强语义时交给引擎的向量检索。
 */
const SYNONYMS: string[][] = [
  ['过敏', '不能吃', '忌口', '不吃'],
  ['生日', '出生', '生辰'],
  ['纪念日', '结婚', '周年'],
  ['密码', '口令', 'wifi', 'wi-fi'],
  ['医生', '医院', '看病', '门诊'],
  ['药', '吃药', '服药', '用药'],
  ['老师', '班主任', '学校'],
  ['爸爸', '父亲', '老爸'],
  ['妈妈', '母亲', '老妈'],
  ['老婆', '妻子', '爱人', '媳妇'],
  ['老公', '丈夫', '爱人'],
  ['孩子', '儿子', '女儿', '小孩'],
  ['车', '汽车', '车牌', '保养'],
  ['保险', '保单', '续保'],
  ['尺码', '尺寸', '码数', '鞋码'],
  ['喜欢', '爱吃', '偏好', '口味'],
];

const CJK = /[\u3400-\u9fff]/;
const STOP = new Set([
  '什么',
  '怎么',
  '多少',
  '哪里',
  '哪个',
  '是不',
  '不是',
  '一下',
  '我们',
  '你们',
  '他们',
  '的是',
  '了吗',
  '记得',
  '知道',
]);

/** 查询扩展：返回去重后的检索词与权重（全部小写）。导出供测试。 */
export function expandQuery(query: string): Array<{ term: string; weight: number }> {
  const out = new Map<string, number>();
  const put = (t: string, w: number) => {
    const k = t.trim().toLowerCase();
    if (!k || STOP.has(k)) return;
    out.set(k, Math.max(out.get(k) ?? 0, w));
  };
  const terms = query
    .toLowerCase()
    .split(/[\s,，。？?！!、；;：:]+/)
    .filter(Boolean);
  for (const t of terms) {
    put(t, 3);
    for (const group of SYNONYMS) {
      if (group.some((g) => t.includes(g))) for (const g of group) put(g, 2);
    }
    // 中文长词拆二元组，解决“女儿对什么过敏”这种整句查询
    const chars = [...t];
    if (chars.length > 2 && chars.some((c) => CJK.test(c))) {
      for (let i = 0; i + 1 < chars.length; i++) {
        const bi = chars.slice(i, i + 2).join('');
        if ([...bi].every((c) => CJK.test(c))) put(bi, 1);
      }
    }
  }
  return [...out].map(([term, weight]) => ({ term, weight })).slice(0, 40);
}

/** 低于这个相似度的向量命中视为不相关（常见中文嵌入模型的经验值）。 */
const SEMANTIC_MIN = 0.45;

export function cosine(a: number[], b: number[]): number {
  const n = Math.min(a.length, b.length);
  let dot = 0;
  let na = 0;
  let nb = 0;
  for (let i = 0; i < n; i++) {
    const x = a[i] ?? 0;
    const y = b[i] ?? 0;
    dot += x * y;
    na += x * x;
    nb += y * y;
  }
  return na === 0 || nb === 0 ? 0 : dot / Math.sqrt(na * nb);
}

function normalizeTags(tags: string[] | undefined): string {
  if (!tags) return '';
  return [...new Set(tags.map((t) => t.trim().replaceAll(',', ' ')).filter(Boolean))].join(',');
}
