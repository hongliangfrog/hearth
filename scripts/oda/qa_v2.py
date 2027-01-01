#!/usr/bin/env python3
"""ODA 问答管线 v2（电脑端参考实现，调好后移植到手机 Kotlin）。

    意图（规则）→ 事件检索（时间过滤 + 关键词 + 向量 + 类别/人物加权，RRF）→ 证据预算
    → 模型做窄任务（挑证据编号 + 一句直接回答，JSON 约束）
    → 程序核验（编号存在；直接回答里的日期、数字、人名必须出现在所挑证据里）
    → 程序渲染（日期、出处由程序写；核验不过就退回到证据原句）

模型永远只看到短的原子事实，不看嘈杂的整段日记；答案里的每一项都能追溯到一条有原文引用的事件。
"""
import datetime, json, os, re, sys, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import odalib as L

PACK = os.environ.get("PACK3", "/data/family_ai/ondevice/journal-pack-v3")
MODEL = os.environ.get("QA_MODEL", "qwen3.5:2b")
MIN_COS = 0.40


class EventIndex:
    def __init__(self, pack=PACK):
        self.events = [json.loads(l) for l in open(os.path.join(pack, "events.jsonl"), encoding="utf-8") if l.strip()]
        vp = os.path.join(pack, "events.f32")
        if os.path.exists(vp) and os.path.getsize(vp) == len(self.events) * 512 * 4:
            self.vecs = L.load_vectors(vp, len(self.events))
        else:
            self.vecs = self.build_vectors(vp)
        self.people = sorted({w for e in self.events for w in e.get("who", []) if 1 < len(w) <= 4}, key=len, reverse=True)

    def build_vectors(self, vp):
        import struct
        vecs = []
        for i in range(0, len(self.events), 32):
            vecs += L.embed([self.text(e) for e in self.events[i:i + 32]])
        with open(vp, "wb") as f:
            for v in vecs:
                f.write(struct.pack("<512f", *v))
        return vecs

    @staticmethod
    def text(e):
        return f"{e['what']} {' '.join(e.get('who', []))} {e.get('quote', '')}"

    def search(self, q, it, k=10):
        qvs = L.embed([q] + it.get("queries", []))
        ts = it["terms"]
        rng = it["range"]
        cand = []
        for i, e in enumerate(self.events):
            s0, s1 = datetime.date.fromisoformat(e["start"]), datetime.date.fromisoformat(e["end"])
            in_time = None
            if rng:
                overlap = not (s1 < rng[0] or s0 > rng[1])
                if not overlap and not e.get("approx"):
                    continue  # 发生日期明确且不在区间：直接排除（双时间的意义所在）
                in_time = overlap
            kw = L.kscore(ts, self.text(e))
            cos = max(L.dot(v, self.vecs[i]) for v in qvs)
            cand.append((i, kw, cos, in_time))
        score = {}

        def add(order, w):
            for r, i in enumerate(order[:60]):
                score[i] = score.get(i, 0.0) + w / (60 + r + 1)

        add([c[0] for c in sorted(cand, key=lambda c: -c[1]) if c[1] > 0], 1.0)
        add([c[0] for c in sorted(cand, key=lambda c: -c[2]) if c[2] >= MIN_COS], 1.0)
        if rng:
            add([c[0] for c in sorted([c for c in cand if c[3]], key=lambda c: -(c[1] + c[2]))], 1.5)
        for c in cand:
            e = self.events[c[0]]
            bonus = 0.0
            if it["kinds"] and e["kind"] in it["kinds"]:
                bonus += 0.006
            if it["who"] and any(w in e.get("who", []) or w in e["what"] for w in it["who"]):
                bonus += 0.006
            if c[0] in score:
                score[c[0]] += bonus
        top = sorted(score.items(), key=lambda x: -x[1])[:k]
        info = {c[0]: c for c in cand}
        return [(self.events[i], s, info[i][1], info[i][2]) for i, s in top]


def fmt_day(e):
    s, t = e["start"][5:], e["end"][5:]
    d = s if s == t else f"{s}~{t}"
    return ("约" + d) if e.get("approx") else d


def evidence_block(evs):
    return "\n".join(f"E{i + 1}（{fmt_day(e)}）{e['what']}" + (f"｜数字：{'、'.join(e['nums'])}" if e.get("nums") else "") for i, e in enumerate(evs))


DATE_RX = re.compile(r"(\d{1,2})[-/月](\d{1,2})[日号]?")
NUM_RX = re.compile(r"\d+(?:\.\d+)?")


def verify_direct(direct, chosen, people):
    """直接回答核验：日期、数字、人名都要出自所挑证据。返回 (是否通过, 原因)。"""
    if not direct or direct.strip() in ("没找到", "无"):
        return False, "空"
    blob = " ".join(e["what"] + " " + e.get("quote", "") + " " + " ".join(e.get("nums", [])) + " " + e["start"] + " " + e["end"] for e in chosen)
    blob_n = blob.replace(" ", "")
    for m in DATE_RX.finditer(direct):
        mo, d = int(m.group(1)), int(m.group(2))
        if not any(f"{mo:02d}-{d:02d}" in x["start"] + x["end"] or f"{mo}月{d}" in blob_n or f"{mo:02d}-{d:02d}" in blob_n for x in chosen):
            return False, f"日期 {m.group(0)} 不在证据里"
    direct_wo_dates = DATE_RX.sub("", direct)
    for n in NUM_RX.findall(direct_wo_dates):
        if n not in blob_n:
            return False, f"数字 {n} 不在证据里"
    for p in people:
        if p in direct and p not in blob:
            return False, f"人物 {p} 不在证据里"
    return True, ""


def answer(q, idx, today, k=10, model=MODEL, trace=False, intent_mode="model"):
    t0 = time.time()
    it = L.intent_model(q, today, model, idx.people) if intent_mode == "model" else dict(L.intent(q, today, idx.people), source="rule")
    hits = idx.search(q, it, k=k)
    evs = [h[0] for h in hits]
    tpl = L.prompt("qa_answer")
    p = tpl.replace("{{QUESTION}}", q).replace("{{EVIDENCE}}", evidence_block(evs) if evs else "（没有找到相关记录）")
    schema = {"type": "object", "properties": {"ids": {"type": "array", "items": {"type": "string"}}, "direct": {"type": "string"}}, "required": ["ids", "direct"]}
    raw, pin, pout = L.chat(model, [{"role": "user", "content": p}], max_tokens=200, fmt=schema, temperature=0)
    try:
        out = json.loads(raw)
    except Exception:
        out = {"ids": [], "direct": ""}
    ids = []
    for x in out.get("ids", []):
        m = re.fullmatch(r"E?(\d+)", str(x).strip())
        if m and 1 <= int(m.group(1)) <= len(evs) and int(m.group(1)) - 1 not in ids:
            ids.append(int(m.group(1)) - 1)
    chosen = [evs[i] for i in ids]
    direct = (out.get("direct") or "").strip()
    ok, why = verify_direct(direct, chosen, idx.people) if chosen else (False, "未选证据")
    # 渲染：一切由程序拼
    if not chosen:
        text = "没找到相关记录。"
    else:
        lines = []
        if ok and not (it["type"] == "list" and len(chosen) > 1 and len(direct) < 6):
            lines.append(direct.rstrip("。") + "。")
        if it["type"] == "list" or not ok or len(chosen) > 1:
            for e in sorted(chosen, key=lambda e: e["start"]):
                lines.append(f"· {fmt_day(e)}：{e['what']}")
        else:
            lines[-1] = lines[-1].rstrip("。") + f"（{fmt_day(chosen[0])}）。"
        src = sorted({e["recorded"] for e in chosen})
        lines.append("—— 出处：" + "、".join(f"{d} 日记" for d in src))
        text = "\n".join(lines)
    res = {"answer": text, "chosen": chosen, "evidence": evs, "direct_ok": ok, "why": why, "intent": it,
           "latency": time.time() - t0, "prompt_tokens": pin, "out_tokens": pout}
    if trace:
        res["prompt"] = p
        res["raw"] = raw
    return res


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("q")
    ap.add_argument("--today", default="2026-10-17")
    ap.add_argument("--trace", action="store_true")
    ap.add_argument("--intent", default="model", choices=["model", "rule"])
    a = ap.parse_args()
    idx = EventIndex()
    r = answer(a.q, idx, datetime.date.fromisoformat(a.today), trace=a.trace, intent_mode=a.intent)
    if a.trace:
        print(r["prompt"])
        print("RAW:", r["raw"])
    print(r["answer"])
    print(f"[{r['latency']:.1f}s prompt={r['prompt_tokens']} direct_ok={r['direct_ok']} {r['why']}] intent={ {k: v for k, v in r['intent'].items() if k != 'terms'} }")
