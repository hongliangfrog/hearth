#!/usr/bin/env python3
"""问答质量评测与门禁（ODA Q2，参照 Ragas 的指标思路，但全部用可复现的程序判定）。

指标（每题算，再汇总）：
  recall    证据召回：金标要点里，有多少条出现在送给模型的证据中（检索的上限）
  complete  完整度：金标要点里，有多少条出现在最终回答中
  noise     混入：回答里出现了标注为"无关"的内容
  unsupported 无依据：回答里的日期 / 数字在证据里找不到（逐个计数）
  refusal   拒答正确：不可回答的题说"没找到"，可回答的题不说"没找到"
  latency   单题耗时（电脑 GPU，仅作相对比较；手机另测）

用法：
  qa_eval.py --pipe v2            # 新管线（模型理解意图）
  qa_eval.py --pipe v2rule        # 新管线（规则意图，对照）
  qa_eval.py --pipe v1            # 旧管线（整段日记 + 自由回答）
  qa_eval.py --pipe v2 --gate     # 与上次保存的基线比，任一核心指标下降就退出码 1
结果写 evals/oda/results/<pipe>-<时间>.jsonl，--save-baseline 存为门禁基线。
"""
import argparse, datetime, json, os, re, sys, time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import odalib as L

GOLD = os.path.join(L.ROOT, "evals/oda/qa_gold.jsonl")
OUT = os.path.join(L.ROOT, "evals/oda/results")
REFUSE = re.compile(r"没找到|没有找到|没有.{0,6}(记录|日记|资料)|查不到")
DATE_RX = re.compile(r"(\d{1,2})[-/月](\d{1,2})[日号]?")
NUM_RX = re.compile(r"\d+(?:\.\d+)?")


def hit(keys, text):
    return all(re.search(k, text) for k in keys)


def unsupported(answer, evidence_text):
    """回答里（去掉程序写的出处行）的日期、数字，证据里没有的个数。"""
    body = "\n".join(l for l in answer.split("\n") if not l.startswith("—— "))
    body = re.sub(r"(?m)^\s*(\d{1,2})[.、)）]\s", " ", body)  # 列表序号不算数字
    # 完整日期：月-日出现在证据里就算有据（证据里常写 10-07，回答里写 2026-10-07）
    body = re.sub(r"20\d\d-(\d\d)-(\d\d)", lambda m: " " if f"{m.group(1)}-{m.group(2)}" in evidence_text else f"{int(m.group(1))}月{int(m.group(2))}日", body)
    body = re.sub(r"20\d\d-(\d\d)(?!-\d)", lambda m: "残缺日期", body)
    ev = evidence_text.replace(" ", "")
    bad = ["残缺日期"] * body.count("残缺日期")
    for m in DATE_RX.finditer(body):
        mo, d = int(m.group(1)), int(m.group(2))
        if not (f"{mo:02d}-{d:02d}" in ev or f"{mo}月{d}" in ev or f"{mo}-{d}" in ev):
            bad.append(m.group(0))
    for n in NUM_RX.findall(DATE_RX.sub("", body)):
        if n not in ev and not re.fullmatch(r"20\d\d", n):
            bad.append(n)
    return bad


def run_v1(q, today, ctx):
    ns = ctx.setdefault("v1", {})
    if not ns:
        src = open(os.path.join(L.HERE, "pc_quality.py"), encoding="utf-8").read().replace("\nmain()\n", "\n")
        g = {"__file__": os.path.join(L.HERE, "pc_quality.py"), "__name__": "pcq"}
        os.environ.setdefault("PACK", "/data/family_ai/ondevice/journal-pack-v2")
        exec(compile(src, "pc_quality", "exec"), g)
        g["MODEL"] = os.environ.get("QA_MODEL", "qwen3.5:2b")
        ns.update(g)
        ns["idx"] = g["Index"]()
    g = ns
    t0 = time.time()
    hits, raw, strong = g["idx"].search(q, today, 8)
    hits = g["relevant"](q, hits)
    now = datetime.datetime.combine(today, datetime.time(10, 0))
    sp = g["system_prompt"](q, hits, now, 300, weak=not strong)
    ans, _, _ = g["ask"](sp, q)
    ev = "\n".join(c["date"] + " " + c["text"] for c in hits)
    return ans, ev, time.time() - t0, {}


def run_v2(q, today, ctx, mode):
    import qa_v2
    if "v2" not in ctx:
        ctx["v2"] = qa_v2.EventIndex()
    r = qa_v2.answer(q, ctx["v2"], today, intent_mode=mode)
    ev = "\n".join(f"{e['start']} {e['end']} {e['what']} {e.get('quote', '')} {' '.join(e.get('nums', []))}" for e in r["evidence"])
    meta = {"intent": {k: (list(v) if isinstance(v, tuple) else v) for k, v in r["intent"].items() if k not in ("terms",)}, "direct_ok": r["direct_ok"], "why": r["why"]}
    return r["answer"], ev, r["latency"], meta


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pipe", default="v2", choices=["v1", "v2", "v2rule"])
    ap.add_argument("--gold", default=GOLD)
    ap.add_argument("--today", default="2026-10-17")
    ap.add_argument("--only")
    ap.add_argument("--show", action="store_true")
    ap.add_argument("--gate", action="store_true")
    ap.add_argument("--save-baseline", action="store_true")
    a = ap.parse_args()
    today = datetime.date.fromisoformat(a.today)
    rows = [json.loads(l) for l in open(a.gold, encoding="utf-8") if l.strip()]
    if a.only:
        rows = [r for r in rows if re.search(a.only, r["id"])]
    ctx, res = {}, []
    for r in rows:
        if a.pipe == "v1":
            ans, ev, sec, meta = run_v1(r["q"], today, ctx)
        else:
            ans, ev, sec, meta = run_v2(r["q"], today, ctx, "model" if a.pipe == "v2" else "rule")
        gold = r.get("gold", [])
        rec = sum(hit(g["keys"], ev) for g in gold)
        com = sum(hit(g["keys"], ans) for g in gold)
        noise = [w for w in r.get("noise", []) if w in ans]
        uns = unsupported(ans, ev) if r["answerable"] else []
        refused = bool(REFUSE.search(ans))
        ok_ref = refused != r["answerable"]
        item = {"id": r["id"], "q": r["q"], "answer": ans, "recall": rec / len(gold) if gold else None, "complete": com / len(gold) if gold else None,
                "noise": noise, "unsupported": uns, "refusal_ok": ok_ref, "latency": round(sec, 1), **meta}
        res.append(item)
        flag = "OK " if (ok_ref and not noise and not uns and (not gold or com == len(gold))) else "BAD"
        print(f"{flag} {r['id']:<12} recall={rec}/{len(gold)} complete={com}/{len(gold)} noise={len(noise)} unsup={len(uns)} refusal_ok={ok_ref} {sec:.1f}s")
        if a.show or flag == "BAD":
            print("    Q:", r["q"])
            print("    A:", ans.replace("\n", "\n       "))
            if uns:
                print("    !! 无依据:", uns)
            if noise:
                print("    !! 混入:", noise)
            if meta.get("intent"):
                print("    intent:", {k: meta["intent"].get(k) for k in ("source", "type", "range", "kinds", "who", "queries")})
    ans_rows = [x for x in res if x["recall"] is not None]
    summ = {
        "pipe": a.pipe, "n": len(res),
        "recall": round(sum(x["recall"] for x in ans_rows) / max(1, len(ans_rows)), 3),
        "complete": round(sum(x["complete"] for x in ans_rows) / max(1, len(ans_rows)), 3),
        "noise_rate": round(sum(1 for x in res if x["noise"]) / max(1, len(res)), 3),
        "unsupported_per_answer": round(sum(len(x["unsupported"]) for x in ans_rows) / max(1, len(ans_rows)), 3),
        "refusal_acc": round(sum(x["refusal_ok"] for x in res) / max(1, len(res)), 3),
        "latency_p50": sorted(x["latency"] for x in res)[len(res) // 2] if res else None,
    }
    print("== " + json.dumps(summ, ensure_ascii=False))
    os.makedirs(OUT, exist_ok=True)
    stamp = datetime.datetime.now().strftime("%m%d-%H%M")
    with open(os.path.join(OUT, f"{a.pipe}-{stamp}.jsonl"), "w", encoding="utf-8") as f:
        f.write(json.dumps(summ, ensure_ascii=False, default=str) + "\n")
        for x in res:
            f.write(json.dumps(x, ensure_ascii=False, default=str) + "\n")
    base_path = os.path.join(OUT, f"baseline-{a.pipe}.json")
    if a.save_baseline:
        json.dump(summ, open(base_path, "w"), ensure_ascii=False)
    if a.gate and os.path.exists(base_path):
        b = json.load(open(base_path))
        worse = [k for k in ("recall", "complete", "refusal_acc") if summ[k] < b[k] - 1e-9] + \
                [k for k in ("noise_rate", "unsupported_per_answer") if summ[k] > b[k] + 1e-9]
        if worse:
            print("!! 门禁不过，变差的指标：", worse)
            sys.exit(1)
        print("门禁通过")


if __name__ == "__main__":
    main()
