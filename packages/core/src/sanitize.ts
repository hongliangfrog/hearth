/**
 * 输出净化（OutputSanitizer，R06 R3 / §4.2）。放在 core：gateway、notify、mcp-server 都依赖它。
 *
 * 职责：把「给主人看的文字」里的内部编号、索引角标、系统标记、资料标签删干净，
 * 同时**绝不动**金额、日期、电话、URL。给模型看的内容（工具参数、"确认编号：…"这类回话）
 * 不在这里净化——那是各个接入点自己决定「净化哪一段」的事（见 §10.3 接入点）。
 *
 * 规则表来自 contracts/cards/sanitize-rules.json 生成的 ./sanitize-rules.gen.ts，
 * 与 Android 读的是同一份规则。
 */
import type { CardAction, CardBlock, CardInput } from './card.js';
import { SANITIZE_RULES as rules } from './sanitize-rules.gen.js';

/** 内部 ID：`前缀_≥8位十六进制`，连带它外层的 `[]（）()` 与前置的「编号 / 确认编号 / ID：」。 */
const ID = new RegExp(
  `(?:(?:确认)?编号|ID|id)?[:：]?\\s*[\\[（(]?\\b(?:${rules.idPrefixes.join('|')})_[0-9a-f]{${rules.idHexMin},}\\b[\\]）)]?`,
  'g',
);
/** 引用角标：`[1]`、`[^1]`、`【3†来源…】`。 */
const FOOTNOTE = /\[\^?\d{1,2}\]|【\d+†[^】]*】/g;
/** 到期标签：`【10-12 到期】` → `（10月12日到期）`（去掉月/日的前导零）。 */
const DUE_TAG = /【(\d{2})-(\d{2}) 到期】/g;

/** 删空的括号对（净化后可能剩下 `（）`、`()`、`[]`、`【】`）。反复清，处理嵌套。 */
const EMPTY_BRACKETS = /[（(]\s*[)）]|\[\s*\]|【\s*】/g;

/**
 * 「粘性字符」——可能出现在一次匹配内部或紧邻其前的字符。流式净化时，
 * 尾部只要还全是粘性字符，就说明可能有个 ID / 角标 / 到期标签没收口，不能放行。
 * 反过来说，第一个「非粘性字符」一定是某次匹配的边界，走到它这里放行是安全的。
 */
const STICKY = new Set<string>([
  ' ',
  '\t',
  '\r',
  '\n',
  '(',
  ')',
  '（',
  '）',
  '[',
  ']',
  '【',
  '】',
  ':',
  '：',
  '-',
  '_',
  '^',
  '.',
  '†',
  '确',
  '认',
  '编',
  '号',
  '到',
  '期',
]);
const isSticky = (ch: string): boolean => STICKY.has(ch) || /[A-Za-z0-9]/.test(ch);

/** 逐字应用 §4.2 的六个步骤。**不做首尾 trim**（否则会破坏流式拼接的等式）。 */
export function sanitizeText(s: string): string {
  let out = s;

  // 1. 删资料/历史标签本身，保留里面的话（`<资料 …>…</资料>` → `…`）。
  for (const tag of rules.dropTags) {
    out = out.replace(new RegExp(`<${tag}(?:\\s[^>]*)?>|</${tag}>`, 'g'), '');
  }
  // 2. 删系统标记与强调角标 token（`[hearth:private]`、`[重点]`、`【主人要求】` 等）。
  for (const token of rules.dropTokens) {
    out = out.split(token).join('');
  }
  // 3. 删内部 ID（连同外层括号与「编号：」前缀）。
  out = out.replace(ID, '');
  // 4. 删引用角标。
  out = out.replace(FOOTNOTE, '');
  // 5. 到期标签改写成大白话。
  out = out.replace(
    DUE_TAG,
    (_m, mm: string, dd: string) => `（${Number(mm)}月${Number(dd)}日到期）`,
  );

  // 6. 收尾：清删空的括号、合并多余的水平空白（不动换行、不 trim 首尾）。
  for (let prev = ''; prev !== out; prev = out) out = out.replace(EMPTY_BRACKETS, '');
  out = out.replace(/[ \t]{2,}/g, ' ');

  return out;
}

/**
 * 流式净化：ID / 标签可能被拆在两个 delta 里。做法是「只放行到最后一个安全边界」——
 * 边界之后全是粘性字符（可能还没收口的匹配）就先攥着，等下一个 delta 或 flush 再说。
 * 保证不变式：`push` 各段 + `flush` 拼起来 === 对整句调 `sanitizeText`。
 */
export class StreamSanitizer {
  private carry = '';

  /** 返回可以安全放行的前缀长度（0 表示一个都不放）。 */
  private safeCut(): number {
    const c = this.carry;
    let cut = -1;
    for (let i = c.length - 1; i >= 0; i--) {
      if (!isSticky(c[i])) {
        cut = i;
        break;
      }
    }
    // 不越过未闭合的 `<`（标签没收到 `>` 前，`<` 及其后都留在 carry 里）。
    const lt = c.lastIndexOf('<');
    const gt = c.lastIndexOf('>');
    if (lt > gt && cut >= lt) cut = lt - 1;
    return cut;
  }

  push(delta: string): string {
    this.carry += delta;
    let cut = this.safeCut();
    // 内存兜底（不是正确性需要）：一整段没有收口边界的文字（正常句子不可能这么长）
    // 才走到这里；ID 最长约 40 字符，真实流几乎总在 512 之前就遇到中文/标点边界。
    if (cut < 0 && this.carry.length > 512) cut = this.carry.length - 1;
    if (cut < 0) return '';
    const out = sanitizeText(this.carry.slice(0, cut + 1));
    this.carry = this.carry.slice(cut + 1);
    return out;
  }

  flush(): string {
    const out = sanitizeText(this.carry);
    this.carry = '';
    return out;
  }
}

/**
 * 卡片净化：引擎递交的 CardInput 里所有「给主人看的文字」都过一遍 sanitizeText，
 * 结构、枚举、内部 id / 工具参数一律不动（evidence 的 label 是给人读的，ref.id 是数据不碰）。
 */
function sanitizeBlock(b: CardBlock): CardBlock {
  switch (b.type) {
    case 'rows':
      return {
        ...b,
        rows: b.rows.map((r) => ({
          ...r,
          label: sanitizeText(r.label),
          text: sanitizeText(r.text),
          ...(r.chip ? { chip: { ...r.chip, text: sanitizeText(r.chip.text) } } : {}),
        })),
      };
    case 'status':
    case 'focus':
      return {
        ...b,
        caption: sanitizeText(b.caption),
        title: sanitizeText(b.title),
        ...(b.sub !== undefined ? { sub: sanitizeText(b.sub) } : {}),
      };
    case 'note':
      return { ...b, text: sanitizeText(b.text) };
    case 'metrics':
      return {
        ...b,
        items: b.items.map((it) => ({
          ...it,
          label: sanitizeText(it.label),
          value: sanitizeText(it.value),
        })),
      };
  }
}

function sanitizeAction(a: CardAction): CardAction {
  const d = a.do;
  let nd: CardAction['do'];
  switch (d.kind) {
    case 'deep':
      nd = { ...d, goal: sanitizeText(d.goal) };
      break;
    case 'ask':
      nd = { ...d, prompt: sanitizeText(d.prompt) };
      break;
    default:
      // tool / batch / dismiss / open：都是可执行数据，文案由 label 承担，不动。
      nd = d;
  }
  return { ...a, label: sanitizeText(a.label), do: nd };
}

export function sanitizeCard(c: CardInput): CardInput {
  return {
    ...c,
    headline: sanitizeText(c.headline),
    ...(c.detail !== undefined ? { detail: sanitizeText(c.detail) } : {}),
    blocks: c.blocks.map(sanitizeBlock),
    actions: c.actions.map(sanitizeAction),
    evidence: c.evidence.map((e) => ({
      ...e,
      label: sanitizeText(e.label),
      ...(e.at !== undefined ? { at: sanitizeText(e.at) } : {}),
    })),
  };
}
