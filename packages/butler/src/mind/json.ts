/**
 * 从模型输出中取出第一个完整的 JSON 值（对象或数组），容忍 ```json 包裹与前后说明文字。
 * 失败返回 undefined，不抛异常。
 */
export function extractJson(raw: string): unknown {
  const text = raw.replace(/```(?:json)?/gi, '');
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch !== '{' && ch !== '[') continue;
    const end = matchClose(text, i);
    if (end < 0) continue;
    try {
      return JSON.parse(text.slice(i, end + 1));
    } catch {
      // 继续找下一个起点
    }
  }
  return undefined;
}

/** 找到与 start 处括号配对的位置（考虑字符串与转义）。 */
function matchClose(s: string, start: number): number {
  const stack: string[] = [];
  let inStr = false;
  let esc = false;
  for (let i = start; i < s.length; i++) {
    const c = s[i] ?? '';
    if (inStr) {
      if (esc) esc = false;
      else if (c === '\\') esc = true;
      else if (c === '"') inStr = false;
      continue;
    }
    if (c === '"') inStr = true;
    else if (c === '{' || c === '[') stack.push(c === '{' ? '}' : ']');
    else if (c === '}' || c === ']') {
      if (stack.pop() !== c) return -1;
      if (stack.length === 0) return i;
    }
  }
  return -1;
}
