#!/usr/bin/env python3
"""日记事件化（ODA 记忆层）：日记 → 原子事实（双时间：发生日期 / 记录日期），每条由程序核验。

借鉴 Mem0 的事实抽取 + Zep/Graphiti 的双时间模型，但不建图（图记忆的召回不全问题见 arXiv 2601.07978）。
抽取提示词与手机共用：apps/android/core/data/src/main/assets/prompts/event_extract.txt

核验（不过就丢，宁缺毋滥）：
  1. quote 必须能在原文里找到（去掉空白和 markdown 符号后子串匹配，或最长公共子串 ≥ 85%）；
  2. nums 里每个数字必须出现在原文里；
  3. who 里每个称呼必须出现在原文里；
  4. when 能解析成日期才算有发生日期，否则标 approx（按记录日期近似）。

用法：eventize.py [--model oda-qwen35-4b] [--out events.jsonl] [--limit N]
结果缓存在 <out>.cache.jsonl，中断后重跑会接着做。
"""
import argparse, datetime, difflib, hashlib, json, os, re, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
PROMPT = os.path.join(ROOT, "apps/android/core/data/src/main/assets/prompts/event_extract.txt")
SRC = "/data/workspace/ai_lm/data/practice/journal-v1/index/chunks.jsonl"
KINDS = {"did", "plan", "result", "insight", "state", "buy", "read"}
PIECE = 900


def norm(s):
    return re.sub(r"[\s*|>#`_~\-—:：，,。.;；、!！?？()（）「」“”\"'【】\[\]]+", "", s)


def merge_sections(rows):
    """原索引的块在同一章节内首尾重叠：按 (日期, 章节) 拼回去，去掉重叠。"""
    out = []
    for r in rows:
        if out and out[-1]["date"] == r["date"] and out[-1]["title"] == r["title"]:
            prev = out[-1]["text"]
            t = r["text"]
            k = 0
            for n in range(min(len(prev), len(t), 400), 10, -1):
                if prev.endswith(t[:n]):
                    k = n
                    break
            out[-1]["text"] = prev + t[k:]
            out[-1]["ids"].append(r["id"])
        else:
            out.append({"date": r["date"], "title": r["title"], "text": r["text"], "ids": [r["id"]], "sensitivity": r.get("sensitivity", "private")})
    return out


def pieces(sec):
    """长章节按行切成 ≤PIECE 字；表格的表头重复到每一片。"""
    lines = sec["text"].split("\n")
    header = []
    if len(lines) > 2 and lines[0].lstrip().startswith("|") and re.fullmatch(r"[\s|:\-]+", lines[1] or "x"):
        header = lines[:2]
    out, cur = [], []
    for l in lines:
        if sum(len(x) + 1 for x in cur) + len(l) > PIECE and cur:
            out.append(cur)
            cur = list(header) if header and l.lstrip().startswith("|") else []
        cur.append(l)
    if cur:
        out.append(cur)
    return ["\n".join(c).strip() for c in out if "\n".join(c).strip()]


MD = re.compile(r"(\d{1,2})[-/月.](\d{1,2})[日号]?")


def parse_when(when, recorded):
    """'10-04' / '10-03 ~ 10-05' / '10月4日' / '09-30 ~ 10-01' → (start, end)；年份取记录日期，月份大于记录月份则算上一年。"""
    if not when:
        return None, None
    rec = datetime.date.fromisoformat(recorded[:10])
    ds = []
    for m in MD.finditer(when):
        mo, d = int(m.group(1)), int(m.group(2))
        if not (1 <= mo <= 12 and 1 <= d <= 31):
            continue
        y = rec.year if mo <= rec.month or (mo - rec.month) <= 0 else rec.year - 1
        try:
            ds.append(datetime.date(y, mo, d))
        except ValueError:
            pass
    m2 = re.search(r"(\d{1,2})[-/](\d{1,2})\s*/\s*(\d{1,2})(?!\d)", when)  # 10-04/05
    if m2 and len(ds) == 1:
        try:
            ds.append(ds[0].replace(day=int(m2.group(3))))
        except ValueError:
            pass
    if not ds:
        return None, None
    return min(ds).isoformat(), max(ds).isoformat()


def quote_ok(quote, text):
    q, t = norm(quote), norm(text)
    if len(q) < 4:
        return False
    if q in t:
        return True
    m = difflib.SequenceMatcher(None, t, q, autojunk=False).find_longest_match(0, len(t), 0, len(q))
    return m.size >= 0.85 * len(q)


def num_ok(n, text):
    digits = re.findall(r"\d+(?:\.\d+)?", n)
    t = text.replace(" ", "")
    return bool(digits) and all(d in t for d in digits)


def verify(f, piece, recorded):
    """返回核验后的事实，或 (None, 原因)。"""
    what = (f.get("what") or "").strip()
    quote = (f.get("quote") or "").strip()
    if len(what) < 4:
        return None, "what 太短"
    if not quote_ok(quote, piece):
        return None, "quote 不在原文"
    kind = f.get("kind") if f.get("kind") in KINDS else "did"
    nums = [n for n in (f.get("nums") or []) if isinstance(n, str) and num_ok(n, piece)]
    who = [w for w in (f.get("who") or []) if isinstance(w, str) and w and w in piece]
    when = f.get("when") or ""
    # 原文没出现的日期不认（防止模型自己编日期）
    if when and not any(norm(m.group(0)) in norm(piece) or f"{int(m.group(1)):02d}-{int(m.group(2)):02d}" in piece for m in MD.finditer(when)):
        when = ""
    start, end = parse_when(when, recorded)
    if start is None:  # 再试试 quote 里有没有日期
        start, end = parse_when(" ".join(m.group(0) for m in MD.finditer(quote)), recorded)
    return {
        "kind": kind, "who": who, "what": what, "nums": nums, "quote": quote,
        "start": start or recorded[:10], "end": end or start or recorded[:10], "approx": start is None,
    }, None


def chat(model, prompt, timeout=300):
    body = {"model": model, "stream": False, "think": False, "format": "json", "options": {"temperature": 0, "num_ctx": 8192, "num_predict": 2000},
            "messages": [{"role": "user", "content": prompt}]}
    req = urllib.request.Request("http://127.0.0.1:11434/api/chat", json.dumps(body).encode(), {"content-type": "application/json"})
    r = json.load(urllib.request.urlopen(req, timeout=timeout))
    return r["message"]["content"]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="oda-qwen35-4b")
    ap.add_argument("--src", default=SRC)
    ap.add_argument("--out", default="/data/family_ai/ondevice/journal-pack-v3/events.jsonl")
    ap.add_argument("--limit", type=int, default=0)
    a = ap.parse_args()
    os.makedirs(os.path.dirname(a.out), exist_ok=True)
    tpl = open(PROMPT, encoding="utf-8").read()
    rows = [json.loads(l) for l in open(a.src, encoding="utf-8") if l.strip()]
    secs = merge_sections(rows)
    work = []
    for s in secs:
        for i, p in enumerate(pieces(s)):
            work.append({"key": hashlib.sha1((s["date"] + s["title"] + p).encode()).hexdigest()[:16], "date": s["date"], "title": s["title"], "text": p,
                         "sensitivity": s["sensitivity"], "src": s["ids"][0]})
    if a.limit:
        work = work[:a.limit]
    cache_path = a.out + ".cache.jsonl"
    cache = {}
    if os.path.exists(cache_path):
        for l in open(cache_path, encoding="utf-8"):
            c = json.loads(l)
            cache[c["key"]] = c
    print(f"章节 {len(secs)}，片段 {len(work)}，已缓存 {sum(1 for w in work if w['key'] in cache)}", file=sys.stderr)
    t0 = time.time()
    with open(cache_path, "a", encoding="utf-8") as cf:
        for n, w in enumerate(work):
            if w["key"] in cache:
                continue
            prompt = tpl.replace("{{RECORDED}}", w["date"]).replace("{{TITLE}}", w["title"]).replace("{{TEXT}}", w["text"])
            try:
                raw = chat(a.model, prompt)
                facts = json.loads(raw).get("facts", [])
            except Exception as e:  # 解析失败记空，下次不重试（避免卡住）；统计里能看到
                facts, raw = [], f"ERR {e}"
            rec = {"key": w["key"], "facts": facts, "raw_ok": not raw.startswith("ERR")}
            cache[w["key"]] = rec
            cf.write(json.dumps(rec, ensure_ascii=False) + "\n")
            cf.flush()
            done = n + 1
            el = time.time() - t0
            print(f"\r{done}/{len(work)}  {el/60:.1f} 分钟", end="", file=sys.stderr)
    print(file=sys.stderr)
    # 核验 + 去重
    events, drop = [], {}
    seen = set()
    for w in work:
        for f in cache.get(w["key"], {}).get("facts", []):
            if not isinstance(f, dict):
                continue
            ev, why = verify(f, w["text"], w["date"])
            if ev is None:
                drop[why] = drop.get(why, 0) + 1
                continue
            sig = (ev["start"], norm(ev["what"])[:24])
            if sig in seen:
                drop["重复"] = drop.get("重复", 0) + 1
                continue
            seen.add(sig)
            ev.update({"id": "ev:" + hashlib.sha1((w["key"] + ev["what"]).encode()).hexdigest()[:12], "recorded": w["date"], "title": w["title"],
                       "src": w["src"], "sensitivity": w["sensitivity"]})
            events.append(ev)
    with open(a.out, "w", encoding="utf-8") as f:
        for e in events:
            f.write(json.dumps(e, ensure_ascii=False) + "\n")
    total = len(events) + sum(drop.values())
    print(json.dumps({"events": len(events), "dropped": drop, "keep_rate": round(len(events) / max(1, total), 3),
                      "approx_date": sum(e["approx"] for e in events)}, ensure_ascii=False))


if __name__ == "__main__":
    main()
