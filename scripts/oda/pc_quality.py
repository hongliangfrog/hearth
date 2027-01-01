#!/usr/bin/env python3
"""电脑端质量调试：和手机用同一份日记包、同一个模型文件、同一份系统提示词，几秒一题。
手机上只做最后复核（耗时、发热、真实环境）。

需要先起两个服务（见 docs/shengji/ODA_VALUE.md「电脑端调试」）：
  llama-server -m qwen3.5-2b-q4_k_m.gguf --port 18080 -c 8192 -ngl 99 --jinja
  llama-server -m bge-small-zh-v1.5-f16.gguf --port 18081 --embedding --pooling cls

用法：pc_quality.py [--file quality.jsonl] [--q 单个问题] [--show] [--k 4] [--excerpt 650]
检索与摘取是 Kotlin 的移植（LocalKnowledge.search / Keywords / LocalAgent.excerpt）；提示词直接读
apps/android/core/data/src/main/assets/prompts/agent_system.txt，和手机共用。
"""
import argparse, datetime, json, math, os, re, struct, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
PACK = os.environ.get("PACK", "/data/family_ai/ondevice/journal-pack")
PROMPT = os.path.join(ROOT, "apps/android/core/data/src/main/assets/prompts/agent_system.txt")
LLM, EMB = "http://127.0.0.1:11434", "http://127.0.0.1:18081"
MODEL = "qwen3.5:2b"  # Ollama + GPU：比 PC 版 llama-server（纯 CPU）快一个数量级，用来迭代；最后在手机上复核
MIN_COS, STRONG_COS = 0.35, 0.55
# 语义锚点：向量最像的前 ANCHORS 段只要够强（≥ STRONG_COS）就保证入选（与 LocalKnowledge.ANCHORS 一致）
ANCHORS = 3
# 「前后怎么变」类问题（同一件事跨几天的经过）：多取几段、按日期分散、按时间顺序给（与 LocalKnowledge.EVOLVE 一致）
EVOLVE = re.compile(r"怎么变|如何变|变化|变了|前后|经过|过程|从.{1,12}到|怎么涨|怎么降|涨上来|降下来|升级|一步步|进展|后来|最后.{0,4}(怎么|多少)|演变|来龙去脉|哪几次|几次|多少次|每次|期间|之后|以来")
EVOLVE_EXTRA = 4
EVOLVE_PER_DATE = 2      # 同一天最多几段：不让一天的长日记把别的日子挤出去
EVOLVE_MIN_COS = 0.45    # 不是「强命中」也收，但要和问题有关：关键词命中 ≥ 1 且 cos ≥ 0.45，或 cos ≥ 0.55

STOP = {"我们", "什么", "怎么", "哪里", "哪儿", "是不", "一下", "那个", "这个", "时候", "是什", "么时", "了吗", "的是", "一个", "没有", "可以", "吗？"}
STOP_CHARS = set("的了吗呢吧啊呀么是在有和与及我你他她它们去过要会能把被就都也还又再")


def han(c):
    return "\u4e00" <= c <= "\u9fff"


def terms(q):
    out = []
    for m in re.finditer(r"[A-Za-z0-9]{2,}", q):
        out.append(m.group().lower())
    h = "".join(c for c in q if han(c))
    for i in range(len(h) - 1):
        bi = h[i:i + 2]
        if bi in STOP or (bi[0] in STOP_CHARS and bi[1] in STOP_CHARS):
            continue
        if bi not in out:
            out.append(bi)
    return out


def kscore(ts, text):
    if not ts:
        return 0.0
    low = text.lower()
    hits, s = 0, 0.0
    for t in ts:
        n = low.count(t)
        if n:
            hits += 1
            s += 1.0 + math.log(n)
    return 0.0 if hits == 0 else s * hits / len(ts)


def matched(ts, text):
    low = text.lower()
    return sum(1 for t in ts if t in low)


def time_range(q, today):
    if any(k in q for k in ("国庆", "十一假期", "十一长假")):
        y = today.year - 1 if today < datetime.date(today.year, 10, 1) else today.year
        return datetime.date(y, 10, 1), datetime.date(y, 10, 8)
    m = re.search(r"(\d{1,2})月(\d{1,2})[日号]", q)
    if m:
        d = datetime.date(today.year, int(m.group(1)), int(m.group(2)))
        if d > today:
            d = d.replace(year=today.year - 1)
        return d, d
    if "今天" in q:
        return today, today
    return None


def post(url, body, timeout=300):
    req = urllib.request.Request(url, json.dumps(body).encode(), {"content-type": "application/json"})
    return json.load(urllib.request.urlopen(req, timeout=timeout))


def embed(text):
    v = post(EMB + "/v1/embeddings", {"input": [text]})["data"][0]["embedding"]
    n = math.sqrt(sum(x * x for x in v)) or 1.0
    return [x / n for x in v]


class Index:
    def __init__(self):
        self.chunks = [json.loads(l) for l in open(PACK + "/chunks.jsonl", encoding="utf-8")]
        raw = open(PACK + "/vectors.f32", "rb").read()
        dim = json.load(open(PACK + "/manifest.json"))["dim"]
        n = len(raw) // 4 // dim
        flat = struct.unpack("<%df" % (n * dim), raw)
        self.vecs = [flat[i * dim:(i + 1) * dim] for i in range(n)]

    def search(self, q, today, k=4):
        ts = terms(q)
        pool = list(range(len(self.chunks)))
        qv = embed(q)
        kw = sorted(((i, kscore(ts, self.chunks[i]["title"] + " " + self.chunks[i]["text"])) for i in pool), key=lambda x: -x[1])
        kw = [x for x in kw if x[1] > 0]
        vec = sorted(((i, sum(a * b for a, b in zip(qv, self.vecs[i]))) for i in pool), key=lambda x: -x[1])
        rng = time_range(q, today)
        timed = []
        if rng:
            timed = [i for i in pool if rng[0] <= datetime.date.fromisoformat(self.chunks[i]["date"][:10]) <= rng[1]]
        score = {}

        def add(lst, w):
            for r, i in enumerate(lst):
                score[i] = score.get(i, 0.0) + w / (60 + r + 1)

        add([i for i, _ in kw[:50]], 1.0)
        add([i for i, c in vec[:50] if c >= MIN_COS], 1.0)
        if timed:
            kd, vd = dict(kw), dict(vec)
            add(sorted(timed, key=lambda i: -(kd.get(i, 0) + vd.get(i, 0)))[:50], 2.0)
        cos = dict(vec)
        top = [i for i, _ in sorted(score.items(), key=lambda x: -x[1])[:k]]
        # RRF 会把「语义一路排前 3、关键词一路没进前 50」的段压到二十名开外（回放 h-ai-rel：语义第 3、cos 0.68，最终第 20）。
        # 够强的语义锚点替换掉末尾的非锚点段，顺序不动。
        anchors = [i for i, c in vec[:ANCHORS] if c >= STRONG_COS]
        for a in anchors:
            if a in top or k <= len(anchors):
                continue
            j = next((t for t in reversed(top) if t not in anchors), None)
            if j is not None:
                top[top.index(j)] = a
        # 问题自己带了时间范围（「国庆期间」）的，时间那一路已经圈好了范围，不再按天分散
        evolve = bool(EVOLVE.search(q)) and not rng and os.environ.get("EVOLVE", "1") != "0"
        if evolve:
            top = evolve_pick([i for i, _ in sorted(score.items(), key=lambda x: -x[1])[:60]],
                              lambda i: self.chunks[i]["date"][:10], lambda i: matched(ts, self.chunks[i]["title"] + " " + self.chunks[i]["text"]), cos, k)
        out = []
        for i in top:
            m = matched(ts, self.chunks[i]["title"] + " " + self.chunks[i]["text"])
            ratio = m / len(ts) if ts else 0
            strong = cos[i] >= STRONG_COS or (m >= 2 and ratio >= 0.4) or (i in timed and (m >= 1 or cos[i] >= 0.4)) or evolve
            out.append((self.chunks[i], strong, cos[i]))
        strong = [c for c, st, _ in out if st]
        return (strong if strong else [c for c, _, cs in out[:3] if cs >= MIN_COS]), out, bool(strong)


def evolve_pick(ranked, date_of, matched_of, cos, k):
    """「哪几次 / 怎么变 / 期间」类问题（跨好几天的同一件事）：按原排序挑 k + EVOLVE_EXTRA 段，
    同一天最多 EVOLVE_PER_DATE 段，只收和问题相关的（关键词命中 ≥ 1 且 cos ≥ EVOLVE_MIN_COS，或 cos ≥ STRONG_COS）；
    最后按日期排好（经过要按时间讲）。纯函数，与 LocalKnowledge.evolvePick 一致。"""
    out, per = [], {}
    for i in ranked:
        if len(out) >= k + EVOLVE_EXTRA:
            break
        d = date_of(i)
        if per.get(d, 0) >= EVOLVE_PER_DATE:
            continue
        c = cos.get(i, 0)
        if (matched_of(i) >= 1 and c >= EVOLVE_MIN_COS) or c >= STRONG_COS:
            out.append(i)
            per[d] = per.get(d, 0) + 1
    return sorted(out, key=date_of)


LISTING = re.compile(r"哪些|列一下|列出|列了|都有|所有|全部|清单|几项|几条|几件|有什么")
SEP_ROW = re.compile(r"^\|[\s:|-]+\|?$")


def focus_table(lines, ts, q):
    """与 LocalTools.focusTable 一致：非列举题只留表头和对得上的行（D7）。"""
    if not ts or LISTING.search(q or ""):
        return lines
    rows = [i for i, l in enumerate(lines) if l.startswith("|") and not SEP_ROW.match(l)]
    if len(rows) < 3:
        return lines
    data = rows[1:]
    hit = [i for i in data if kscore(ts, lines[i]) >= 0.3]
    if not hit or len(hit) == len(data):
        return lines
    drop = set(data) - set(hit)
    return [l for i, l in enumerate(lines) if i not in drop] + [f"（表里其余 {len(drop)} 行与问题无关，已略）"]


def excerpt(text, ts, mx, q=""):
    """与 LocalTools.excerpt（Kotlin）一致：锚点前 1 行 + 往后连续窗口；有删节时末尾标注。"""
    lines = focus_table([l.strip() for l in text.split("\n") if l.strip()], ts, q)
    if sum(len(l) + 1 for l in lines) <= mx:
        return "\n".join(lines)
    scores = [kscore(ts, l) for l in lines]
    anchors = sorted([i for i in range(len(lines)) if scores[i] > 0], key=lambda i: -scores[i])[:3] or [0]
    chosen, used = set(), [0]

    def take(i):
        if i < 0 or i >= len(lines) or i in chosen:
            return True
        if used[0] + len(lines[i]) + 1 > mx:
            return False
        chosen.add(i)
        used[0] += len(lines[i]) + 1
        return True

    share = mx // len(anchors)
    for a in anchors:
        start = used[0]
        take(a)
        if a > 0 and len(lines[a - 1]) <= 80:
            take(a - 1)
        j = a + 1
        while j < len(lines) and used[0] - start < share and take(j):
            j += 1
    k = 0
    while k < len(lines) and take(k):
        k += 1
    out, prev = [], -2
    for i in sorted(chosen):
        if prev >= 0 and i != prev + 1:
            out.append("…")
        out.append(lines[i])
        prev = i
    if len(chosen) < len(lines):
        out.append("（本段有删节）")
    return "\n".join(out)


def relevant(q, hits):
    """去掉和问题没有共同词的片段（只靠语义沾边的），保留命中词数 >= 最佳的一半的。"""
    ts = terms(q)
    if not ts or not hits:
        return hits
    m = [matched(ts, c["title"] + " " + c["text"]) for c in hits]
    best = max(m)
    if best == 0:
        return hits[:3]
    keep = [c for c, x in zip(hits, m) if x >= max(1, math.ceil(best * 0.5))]
    return keep


def system_prompt(q, hits, now, ex_len, weak=False):
    tpl = open(PROMPT, encoding="utf-8").read().rstrip()
    wk = "一二三四五六日"[now.weekday()]
    day = now.strftime("%Y-%m-%d %H:%M ") + "星期" + wk
    data = ""
    if hits:
        ts = terms(q)
        body = "\n\n".join("【%s · %s】\n%s" % (c["date"], c["title"], excerpt(c["text"], ts, ex_len)) for i, c in enumerate(hits[:8]))
        note = "\n（以下资料只是可能相关；如果里面没有答案，就直接说没找到。）" if weak else ""
        data = "\n\n<资料 来源=\"本机资料\">" + note + "\n" + body + "\n</资料>\n引用资料时，在相关句末写出资料的日期，格式如（2026-10-07）。"
    return tpl.replace("{{DAY}}", day).replace("{{TOMORROW}}", (now + datetime.timedelta(days=1)).strftime("%Y-%m-%d")).replace("{{SKILLS}}", "").replace("{{DATA}}", data)


def ask(sys_prompt, q, max_tokens=500):
    t0 = time.time()
    r = post(LLM + "/v1/chat/completions", {
        "model": MODEL, "messages": [{"role": "system", "content": sys_prompt}, {"role": "user", "content": q}],
        "max_tokens": max_tokens, "temperature": 0.3, "reasoning_effort": "none",
    })
    msg = r["choices"][0]["message"]
    return (msg.get("content") or "").strip(), time.time() - t0, r.get("usage", {})


def grade(exp, ans):
    problems = []
    for rx in exp.get("must", []):
        if not re.search(rx, ans):
            problems.append("缺少事实 /%s/" % rx)
    any2 = exp.get("any2")
    if any2 and sum(1 for w in any2 if w in ans) < 2:
        problems.append("应至少提到 2 项 %s" % any2)
    if re.search(r"（日期）|\(日期\)|\[\d+\]", ans):
        problems.append("模板残留")
    if exp.get("text") and not re.search(exp["text"], ans):
        problems.append("应表示没找到")
    if exp.get("not_text") and re.search(exp["not_text"], ans):
        problems.append("编造内容")
    if re.search(r"根据(资料|记录|日记)(记载|显示|来看)?[:：，,]|以下是|未明确", ans[:30]) or "未明确" in ans:
        problems.append("套话/废话")
    for w in exp.get("not_has", []):
        if w in ans:
            problems.append("混入无关内容 %s" % w)
    if re.search(r"请问|还有什么(可以|需要)|需要我.{0,6}(吗|？)", ans[-40:]):
        problems.append("结尾客套")
    return problems


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--file", default=os.path.join(ROOT, "evals/oda/quality.jsonl"))
    ap.add_argument("--q")
    ap.add_argument("--show", action="store_true")
    ap.add_argument("--k", type=int, default=4)
    ap.add_argument("--excerpt", type=int, default=650)
    ap.add_argument("--today", default="2026-10-17")
    a = ap.parse_args()
    idx = Index()
    today = datetime.date.fromisoformat(a.today)
    now = datetime.datetime.combine(today, datetime.time(10, 0))
    rows = [{"id": "adhoc", "input": a.q, "expect": {}}] if a.q else [json.loads(l) for l in open(a.file, encoding="utf-8") if l.strip()]
    ok = 0
    for r in rows:
        q = r["input"]
        hits, raw, strong = idx.search(q, today, a.k)
        hits = relevant(q, hits)
        sp = system_prompt(q, hits, now, a.excerpt, weak=not strong)
        ans, sec, usage = ask(sp, q)
        probs = grade(r.get("expect", {}), ans)
        ok += not probs
        print("[%s] %s  %.1fs  prompt=%s tok  检索=%s" % ("PASS" if not probs else "FAIL", r["id"], sec, usage.get("prompt_tokens"), [(c["date"], c["title"][:10], round(cs, 2), st) for c, st, cs in raw]))
        if probs or a.show:
            print("   Q:", q)
            print("   A:", ans.replace("\n", "\n      "))
            for p in probs:
                print("   !!", p)
    print("== 通过 %d/%d" % (ok, len(rows)))


main()
