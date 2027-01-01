"""ODA 问答管线的电脑端共享库（与手机端 Kotlin 实现一一对应，便于在电脑上调好再移植）。

内容：中文关键词（Keywords 的移植）、时间表达解析（TimeExpr 的扩展版）、问题意图解析、
事件库与原文块的加载与检索、模型调用（Ollama，GPU）。
"""
import datetime, json, math, os, re, struct, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
PROMPTS = os.path.join(ROOT, "apps/android/core/data/src/main/assets/prompts")
OLLAMA = os.environ.get("OLLAMA", "http://127.0.0.1:11434")
EMB = os.environ.get("EMB", "http://127.0.0.1:18081")

# ---------------------------------------------------------------- 关键词
STOP = {"我们", "什么", "怎么", "哪里", "哪儿", "是不", "一下", "那个", "这个", "时候", "是什", "么时", "了吗", "的是", "一个", "没有", "可以",
        "哪些", "哪天", "多久", "多少", "几点", "期间", "后来", "当时", "一般", "情况", "有什", "什么时"}
STOP_CHARS = set("的了吗呢吧啊呀么是在有和与及我你他她它们去过要会能把被就都也还又再")


def han(c):
    return "\u4e00" <= c <= "\u9fff"


def terms(q):
    out = []
    for m in re.finditer(r"[A-Za-z0-9]{2,}", q):
        if m.group().lower() not in out:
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


def norm(s):
    return re.sub(r"[\s*|>#`_~\-—:：，,。.;；、!！?？()（）「」“”\"'【】\[\]《》]+", "", s)


# ---------------------------------------------------------------- 时间
CN_NUM = {"一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}


def _date(y, m, d):
    try:
        return datetime.date(y, m, d)
    except ValueError:
        return None


def past_md(today, m, d):
    x = _date(today.year, m, d)
    if x and x > today:
        x = _date(today.year - 1, m, d)
    return x


def time_range(q, today):
    """问题里的时间说法 → (起, 止, 标签)。认不出返回 None。只认明确说法，不猜。"""
    m = re.search(r"(20\d{2})[-/.年](\d{1,2})[-/.月](\d{1,2})", q)
    if m:
        d = _date(int(m.group(1)), int(m.group(2)), int(m.group(3)))
        if d:
            return d, d, d.isoformat()
    m = re.search(r"(\d{1,2})月(\d{1,2})[日号]|(?<!\d)(\d{1,2})-(\d{1,2})(?!\d)", q)
    if m:
        mo, dd = (m.group(1), m.group(2)) if m.group(1) else (m.group(3), m.group(4))
        d = past_md(today, int(mo), int(dd))
        if d:
            return d, d, d.isoformat()
    if any(k in q for k in ("国庆", "十一假期", "十一长假")):
        y = today.year if today >= datetime.date(today.year, 10, 1) else today.year - 1
        return datetime.date(y, 10, 1), datetime.date(y, 10, 8), "国庆"
    if "今天" in q:
        return today, today, "今天"
    if "昨天" in q:
        d = today - datetime.timedelta(days=1)
        return d, d, "昨天"
    if "前天" in q:
        d = today - datetime.timedelta(days=2)
        return d, d, "前天"
    if "上周" in q or "上个星期" in q:
        mon = today - datetime.timedelta(days=today.weekday() + 7)
        return mon, mon + datetime.timedelta(days=6), "上周"
    if "这周" in q or "本周" in q:
        mon = today - datetime.timedelta(days=today.weekday())
        return mon, today, "这周"
    if "上个月" in q:
        first = today.replace(day=1)
        last = first - datetime.timedelta(days=1)
        return last.replace(day=1), last, "上个月"
    if "这个月" in q or "本月" in q:
        return today.replace(day=1), today, "这个月"
    m = re.search(r"(\d{1,2}|[一二三四五六七八九十]{1,2})月(份)?", q)
    if m:
        g = m.group(1)
        mo = int(g) if g.isdigit() else (10 + CN_NUM.get(g[-1], 0) if g.startswith("十") and len(g) > 1 else CN_NUM.get(g, 0))
        if 1 <= mo <= 12:
            y = today.year if mo <= today.month else today.year - 1
            first = datetime.date(y, mo, 1)
            nxt = datetime.date(y + (mo == 12), mo % 12 + 1, 1)
            return first, nxt - datetime.timedelta(days=1), f"{mo}月"
    if "最近" in q or "这几天" in q or "近期" in q:
        return today - datetime.timedelta(days=14), today, "最近"
    return None


# ---------------------------------------------------------------- 意图
KIND_HINTS = [
    ("read", r"读|书|看了.*(课|页)|学习|课程"),
    ("buy", r"买|采购|购"),
    ("plan", r"打算|待办|计划|要做|下一步|准备|节后"),
    ("result", r"效果|缓解|结果|怎么样了|后来|处理|进步|反馈"),
    ("insight", r"心得|认识|体会|建议|发现|方法|教训|收获|观点"),
    ("state", r"身体|状态|睡|心情|累|困|鼻炎|感冒|病"),
]


def intent(q, today, people=()):
    """问题意图（纯规则，可单测）：类型、时间、类别、人物、要查的词。"""
    if re.search(r"哪些|有什么|都(做|干|读|买|去)|列(出|一下)|几件|多少件|清单", q):
        qtype = "list"
    elif re.search(r"哪天|几号|什么时候|何时|哪一天|日期", q):
        qtype = "when"
    elif re.search(r"多久|多长时间|多少|几点|几个|几次|多远|几公里|几页", q):
        qtype = "amount"
    elif re.search(r"怎么|如何|为什么|方案|办法", q):
        qtype = "how"
    else:
        qtype = "fact"
    kinds = [k for k, rx in KIND_HINTS if re.search(rx, q)]
    who = [p for p in people if p in q]
    rng = time_range(q, today)
    return {"type": qtype, "range": rng, "kinds": kinds, "who": who, "terms": terms(q)}


KINDS = {"did", "plan", "result", "insight", "state", "buy", "read"}
TYPES = {"list", "when", "amount", "how", "fact"}
INTENT_SCHEMA = {"type": "object", "properties": {
    "type": {"type": "string", "enum": sorted(TYPES)}, "time_text": {"type": "string"},
    "kinds": {"type": "array", "items": {"type": "string"}}, "people": {"type": "array", "items": {"type": "string"}},
    "queries": {"type": "array", "items": {"type": "string"}}}, "required": ["type", "time_text", "kinds", "people", "queries"]}


def intent_model(q, today, model, people=()):
    """模型理解问题（JSON schema 约束）+ 程序做确定性部分（时间换算、合法性校验）；模型失败退回规则。"""
    base = intent(q, today, people)
    try:
        raw, pin, pout = chat(model, [{"role": "user", "content": prompt("qa_intent").replace("{{TODAY}}", today.isoformat()).replace("{{QUESTION}}", q)}],
                              max_tokens=160, fmt=INTENT_SCHEMA, temperature=0)
        j = json.loads(raw)
    except Exception as e:
        base["source"] = "rule(fallback:%s)" % type(e).__name__
        return base
    it = dict(base)
    if j.get("type") in TYPES:
        it["type"] = j["type"]
    tt = (j.get("time_text") or "").strip()
    # 时间换算永远由程序做：模型给的原话先试，不行再用整句
    rng = time_range(tt, today) if tt else None
    it["range"] = rng or base["range"]
    it["kinds"] = [k for k in j.get("kinds", []) if k in KINDS] or base["kinds"]
    it["who"] = list(dict.fromkeys([p for p in j.get("people", []) if isinstance(p, str) and 0 < len(p) <= 6] + base["who"]))
    qs = [x.strip() for x in j.get("queries", []) if isinstance(x, str) and 1 < len(x.strip()) <= 40][:3]
    it["queries"] = qs
    extra = []
    for x in qs:
        extra += terms(x)
    it["terms"] = list(dict.fromkeys(base["terms"] + extra))
    it["source"] = "model"
    it["intent_tokens"] = (pin, pout)
    return it


# ---------------------------------------------------------------- 模型与向量
def post(url, body, timeout=300):
    req = urllib.request.Request(url, json.dumps(body).encode(), {"content-type": "application/json"})
    return json.load(urllib.request.urlopen(req, timeout=timeout))


def embed(texts):
    data = post(EMB + "/v1/embeddings", {"input": texts})["data"]
    out = []
    for d in sorted(data, key=lambda x: x["index"]):
        v = d["embedding"]
        n = math.sqrt(sum(x * x for x in v)) or 1.0
        out.append([x / n for x in v])
    return out


def chat(model, messages, max_tokens=500, fmt=None, temperature=0.2):
    body = {"model": model, "stream": False, "think": False, "messages": messages,
            "options": {"temperature": temperature, "num_ctx": 8192, "num_predict": max_tokens}}
    if fmt is not None:
        body["format"] = fmt
    r = post(OLLAMA + "/api/chat", body)
    return r["message"]["content"], r.get("prompt_eval_count", 0), r.get("eval_count", 0)


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def load_vectors(path, n, dim=512):
    raw = open(path, "rb").read()
    flat = struct.unpack("<%df" % (n * dim), raw[: n * dim * 4])
    return [flat[i * dim:(i + 1) * dim] for i in range(n)]


def prompt(name):
    return open(os.path.join(PROMPTS, name + ".txt"), encoding="utf-8").read().rstrip()
