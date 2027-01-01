import { DISCIPLINES, type DisciplineId, type SubjectKind } from '@hearth/core';

/**
 * 专业预选（R06 M7，SPEC §13.3）。Hearth 按对象内容先挑 3–5 个专业视角，引擎可在 replaced 里最多替换 2 个。
 * 结果必须稳定（同输入同输出），且长度永远落在 3–5，否则建议页会忽长忽短。
 */

/** 各对象类型的默认专业（关键词命中不够时按顺序补位）。 */
const KIND_DEFAULTS: Record<SubjectKind, DisciplineId[]> = {
  matter: ['planning', 'finance', 'family'],
  plan: ['planning', 'psychology', 'finance'],
  reminder: ['planning', 'family', 'risk'],
  goal: ['planning', 'psychology', 'finance'],
  calendar: ['planning', 'travel', 'family'],
  card: ['planning', 'finance', 'family'],
  topic: ['planning', 'finance', 'psychology'],
};

/** DISCIPLINES 里的顺序索引：命中数并列时按这个顺序排，保证稳定。 */
const ORDER: Record<string, number> = Object.fromEntries(
  DISCIPLINES.map((d, i) => [d.id, i]),
) as Record<string, number>;

/** 统计每个专业 keywords 在 text 里的命中次数（同一关键词出现多次累加）。 */
function hitCounts(text: string): Map<DisciplineId, number> {
  const counts = new Map<DisciplineId, number>();
  for (const d of DISCIPLINES) {
    let n = 0;
    for (const kw of d.keywords) {
      let from = 0;
      for (;;) {
        const at = text.indexOf(kw, from);
        if (at < 0) break;
        n += 1;
        from = at + kw.length;
      }
    }
    if (n > 0) counts.set(d.id, n);
  }
  return counts;
}

/** 预选 3–5 个专业：关键词命中降序 → 默认补位 → planning 兜底 → 去重截到 5。 */
export function preselectDisciplines(kind: SubjectKind, text: string): DisciplineId[] {
  const counts = hitCounts(text ?? '');
  const hitIds = [...counts.keys()].sort((a, b) => {
    const diff = (counts.get(b) ?? 0) - (counts.get(a) ?? 0);
    return diff !== 0 ? diff : ORDER[a] - ORDER[b];
  });

  const out: DisciplineId[] = [];
  const push = (id: DisciplineId): void => {
    if (!out.includes(id)) out.push(id);
  };

  for (const id of hitIds) push(id);
  // 不足 3 个用默认专业补位（默认数组本身互不相同，最多补到 3）。
  for (const id of KIND_DEFAULTS[kind]) {
    if (out.length >= 3) break;
    push(id);
  }
  // 时间管理是几乎所有建议都需要的兜底视角；没进且还没到 5 个时补上。
  if (!out.includes('planning') && out.length < 5) push('planning');

  // 最多 5 个（与 ADVICE_LIMITS.perspectives 上限一致）。
  return out.slice(0, 5);
}
