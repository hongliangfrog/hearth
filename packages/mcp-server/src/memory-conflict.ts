import type { Scope, Store } from '@hearth/store';

/*
 * 记忆冲突检测（需求 6.2、6.3）。
 *
 * 新记忆写入前，抽出"主语 + 属性 + 值"（如 女儿 / 过敏 / 花生）。同一个主语和属性下已有不同的值，
 * 就不直接覆盖，而是生成一条待确认（"你之前说女儿鞋码是 30，现在说 31，以哪个为准？"）。
 *
 * 档案类事实（生日、血型、过敏、车牌、手机号、住址）值得长期准确：确认后同时写入 profile_fact，
 * 管家入职档案和"相关记忆"检索都用同一份。
 *
 * 规则抽取，不用模型：确定、可测、不花钱。抽不出来就当没有冲突（宁可漏判也不乱拦）。
 */

export interface Fact {
  subject: string;
  attribute: string;
  value: string;
}

export type ExtractedFact = Fact & { profile: boolean };

const SUBJECTS =
  '(我|老婆|老公|妻子|丈夫|爸爸|妈妈|爸|妈|女儿|儿子|孩子|宝宝|爷爷|奶奶|外公|外婆|岳父|岳母|公公|婆婆|姐姐|哥哥|弟弟|妹妹|宠物|猫|狗)';

interface Pattern {
  attribute: string;
  profile: boolean;
  re: RegExp;
}

const PATTERNS: readonly Pattern[] = [
  { attribute: '过敏', profile: true, re: new RegExp(`${SUBJECTS}(?:的)?(?:对)?([^，。；,.\\s]{1,12}?)过敏`) },
  { attribute: '生日', profile: true, re: new RegExp(`${SUBJECTS}(?:的)?生日(?:是|在|为)?([0-9一二三四五六七八九十月日号/.-]{2,12})`) },
  { attribute: '血型', profile: true, re: new RegExp(`${SUBJECTS}(?:的)?血型(?:是|为)?([ABOabo]{1,2}[+-]?型?)`) },
  {
    attribute: '车牌',
    profile: true,
    re: new RegExp(`${SUBJECTS}?(?:的)?车牌(?:号)?(?:是|为)?([京沪津渝冀晋蒙辽吉黑苏浙皖闽赣鲁豫鄂湘粤桂琼川贵云藏陕甘青宁新][A-Z][A-Z0-9]{5,6})`),
  },
  { attribute: '手机号', profile: true, re: new RegExp(`${SUBJECTS}(?:的)?(?:手机|电话)(?:号码?)?(?:是|为)?(1[3-9]\\d{9})`) },
  { attribute: '鞋码', profile: false, re: new RegExp(`${SUBJECTS}(?:的)?(?:鞋码|鞋子尺码)(?:是|为)?([3-4]\\d(?:\\.5)?)码?`) },
  { attribute: '学校', profile: false, re: new RegExp(`${SUBJECTS}(?:在|就读于|读)([^，。；,.\\s]{2,14}?(?:学校|小学|中学|幼儿园|大学))`) },
  { attribute: '工作单位', profile: false, re: new RegExp(`${SUBJECTS}(?:在|就职于)([^，。；,.\\s]{2,14}?(?:公司|医院|银行|单位))(?:上班|工作)`) },
];

function normalizeSubject(s: string): string {
  const alias: Record<string, string> = { 爸: '爸爸', 妈: '妈妈', 妻子: '老婆', 丈夫: '老公', 宝宝: '孩子' };
  return alias[s] ?? s;
}

/** 从一句话里抽事实（可能多条）。车牌等不带主语的默认主语为"我"。 */
export function extractFacts(text: string): ExtractedFact[] {
  const out: ExtractedFact[] = [];
  for (const p of PATTERNS) {
    const m = p.re.exec(text);
    if (!m) continue;
    const hasSubject = m.length >= 3;
    const subject = normalizeSubject(hasSubject ? (m[1] ?? '我') : '我');
    const value = ((hasSubject ? m[2] : m[1]) ?? '').trim();
    if (!value || value === subject) continue;
    out.push({ subject, attribute: p.attribute, value, profile: p.profile });
  }
  return out;
}

export type ConflictVerdict =
  | { kind: 'none' }
  | { kind: 'same'; existingId: string }
  | { kind: 'conflict'; existingId: string; existingValue: string; fact: Fact };

const norm = (s: string): string => s.replace(/[\s号型]/g, '').toLowerCase();

/**
 * 判断新事实和已有记忆是否冲突（纯函数）。
 * - 值相同 → same（不必重复写）；
 * - 值不同 → conflict；
 * - "过敏"可以并存多个过敏原：除非文字里有替换语义（不再 / 改成 / 更正……），否则视为补充，不拦。
 */
export function judgeConflict(
  fact: Fact,
  existing: ReadonlyArray<{ id: string; value: string }>,
  newText: string,
): ConflictVerdict {
  for (const e of existing) if (norm(e.value) === norm(fact.value)) return { kind: 'same', existingId: e.id };
  const first = existing[0];
  if (!first) return { kind: 'none' };
  const additive = fact.attribute === '过敏' && !/(不再|不对|已经不|改成|其实是|更正|不是)/.test(newText);
  if (additive) return { kind: 'none' };
  return { kind: 'conflict', existingId: first.id, existingValue: first.value, fact };
}

/** 冲突确认的话。 */
export function conflictQuestion(fact: Fact, existingValue: string): string {
  return `你之前说${fact.subject}的${fact.attribute}是「${existingValue}」，现在说的是「${fact.value}」，以哪个为准？`;
}

export interface ConflictCheck {
  verdict: ConflictVerdict;
  fact?: ExtractedFact;
}

/** 保存前检查：取第一条有意义的判断。 */
export function checkMemoryConflict(store: Store, scope: Scope, content: string): ConflictCheck {
  const facts = extractFacts(content);
  for (const fact of facts) {
    const rows = store.db
      .prepare<[string, string, string, string], { id: string; content: string }>(
        `SELECT id, content FROM memory
         WHERE household_id = ? AND (owner_member_id = ? OR visibility = 'household') AND subject = ? AND attribute = ?`,
      )
      .all(scope.householdId, scope.memberId, fact.subject, fact.attribute);
    const existing = rows.map((r) => ({
      id: r.id,
      value: extractFacts(r.content).find((f) => f.attribute === fact.attribute)?.value ?? r.content,
    }));
    const verdict = judgeConflict(fact, existing, content);
    if (verdict.kind !== 'none') return { verdict, fact };
  }
  return { verdict: { kind: 'none' }, fact: facts[0] };
}

/** 给刚写入的记忆标上主语 / 属性（冲突检测的索引）。 */
export function tagMemorySubject(store: Store, memoryId: string, fact: Fact): void {
  store.db.prepare('UPDATE memory SET subject = ?, attribute = ? WHERE id = ?').run(fact.subject, fact.attribute, memoryId);
}

/** 档案类事实写入 profile_fact（同一 category + key 覆盖）。 */
export function writeProfileFact(store: Store, householdId: string, fact: Fact): void {
  store.profile.set(householdId, [{ category: 'members', key: `${fact.subject}.${fact.attribute}`, value: fact.value }]);
}
