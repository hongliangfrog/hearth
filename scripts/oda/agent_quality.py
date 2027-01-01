#!/usr/bin/env python3
"""智能体团队的真实场景评测（电脑端，不要手机）。

单聊：每位同事接一个生活里的真问题；群聊：几位一起解决一件事。提示词、工具清单、群聊规则和手机同一份：
  - 单聊走 replay.run_turn（同手机 LocalAgent 的云端链路，工具结果用场景里给的模拟值）
  - 群聊按 GroupHost.send：谁说话（@ → 只是应一声就沉默 → 在回答谁的问题 → 选择器 → 关键词 → 大总管），
    第 1 轮各说各的（互相看不见），第 2 轮被 @ 到的同事接着说（最多 2 位），写操作都是提议，去重后出小结。
除了场景自己的期望（工具、正则、谁该说话），每条回答都过一遍通用检查：开场套话、只问不答、问题太多、太长、
ISO 时间格式、群里 @ 了不在群里的人、把自己能办的事 @ 给同事、说放进小结却没调工具、两位说的是同一件事。
判分以人看为准：输出的 .md 是逐条记录。

用法：agent_quality.py [--file evals/agents/quality.jsonl] [--only 正则] [--out 目录] [--today 2026-11-01]
"""
import argparse, datetime, importlib.util, json, os, re, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
spec = importlib.util.spec_from_file_location("replay", os.path.join(HERE, "replay.py"))
R = importlib.util.module_from_spec(spec)
spec.loader.exec_module(R)
gspec = importlib.util.spec_from_file_location("group_replay", os.path.join(HERE, "group_replay.py"))
G = importlib.util.module_from_spec(gspec)
gspec.loader.exec_module(G)

AGENTS = os.path.join(ROOT, "apps/android/core/data/src/main/assets/agents")
WRITE_TOOLS = set(G.WRITE_TOOLS)
LABEL = {  # 小结里的说法（同 ProposalText 的动词）
    "reminder_create": "提醒", "matter_upsert": "记事项", "calendar_write": "记日程", "txn_add": "记账", "meal_log": "记一餐",
    "fact_upsert": "存进档案", "note_save": "记笔记", "shop_add": "加进购物清单", "shop_done": "勾掉", "reading_log": "记读书",
    "card_add": "做复习卡", "belief_note": "记下观点", "profile_set": "记进健康档案", "goal_create": "建目标", "plan_create": "定计划",
    "plan_progress": "计划进度", "matter_update": "改事项", "reminder_delete": "删提醒", "decision_memo": "出决策备忘", "card_grade": "复习打分",
}


def all_agents():
    out = {}
    for d in sorted(os.listdir(AGENTS)):
        p = os.path.join(AGENTS, d, "AGENT.md")
        if os.path.exists(p):
            h = dict(re.findall(r"^([a-z_]+):\s*(.*)$", open(p, encoding="utf-8").read().split("---")[1], re.M))
            out[d] = {"id": d, "name": h["name"].strip(), "duty": h.get("duty", "").strip(),
                      "keywords": [x.strip() for x in h.get("keywords", "").strip("[] ").split(",") if x.strip()]}
    return out


TEAM = all_agents()
NAMES = {a["name"]: a["id"] for a in TEAM.values()}


# ---------------------------------------------------------------- GroupRules 的移植
LIST_ITEM = re.compile(r"^\s*([-•·*]|\d{1,2}[.、)])\s*\S")


def cap_sentences(text, n=3, max_items=5):
    """与 GroupRules.capSentences 一致：最多 n 句；连着的清单算一句，最多 5 项。"""
    t = text.strip()
    if not t:
        return t
    lines = t.split("\n")
    tail = lines[-1] if re.match(r"^\s*(依据|来源|出处)[:：]", lines[-1]) else None
    main = ("\n".join(lines[:-1]) if tail else t).strip()
    units, prose = [], ""

    def flush(p):
        cur = ""
        for ch in p:
            cur += ch
            if ch in "。！？!?\n":
                if cur.strip():
                    units.append(cur)
                cur = ""
        if cur.strip():
            units.append(cur)

    ls = main.split("\n")
    i = 0
    while i < len(ls):
        if LIST_ITEM.search(ls[i]):
            flush(prose)
            prose = ""
            items = []
            while i < len(ls) and LIST_ITEM.search(ls[i]):
                items.append(ls[i])
                i += 1
            shown = items[:max_items] + ([f"…还有 {len(items) - max_items} 条"] if len(items) > max_items else [])
            units.append("\n".join(shown) + "\n")
        else:
            prose += ls[i] + "\n"
            i += 1
    flush(prose)
    kept = "".join(units[:n]).rstrip()
    return kept.rstrip() + "\n" + tail.strip() if tail else kept


QUIET = re.compile(r"^[（(【\[]?\s*(无|不用补充|无需补充|没有要补充的?|无补充|略)\s*[）)】\]]?[。.！!]?$")
NOTHING_NEW = re.compile(r"不用重复|不重复了|就不重复|不用再(建|记|提|说)|已经(记|建|说|提)了|同意|没什么要补充|没有要补充|我这边就不")
HANDOFF = re.compile(r"不归我管|不是我管|不归我|归.{1,6}管|(直接)?问(问)?(他|她)|找(他|她)|直接问|交给|更在行|更专业|该找|应该找|去找|可以找|我不管|管不了|不在我")


def is_quiet(t):
    """与 GroupRules.isQuiet 一致。"""
    t = t.strip()
    return bool(QUIET.match(t)) or (len(t) <= 30 and bool(NOTHING_NEW.search(t)))


def handoffs(text, members):
    """与 GroupRules.handoffs 一致：@ 到的，加上点了名的转交；大总管不接第 2 轮。"""
    out = mentions(text, members)
    if HANDOFF.search(text):
        out += [m["id"] for m in members if any(al in text for al in aliases(m))]
    return [x for x in dict.fromkeys(out) if x != "chief"]


def near_duplicate(a, b):
    x, y = norm(a), norm(b)
    if len(x) < 12 or len(y) < 12:
        return False
    gx = {x[k:k + 3] for k in range(len(x) - 2)}
    gy = {y[k:k + 3] for k in range(len(y) - 2)}
    return len(gx & gy) / min(len(gx), len(gy)) > 0.6


def tidy_mentions(text, members):
    """与 GroupRules.tidyMentions 一致：去掉 @主人；@ 了不在群里的同事，留名字去掉 @。"""
    t = re.sub(r"@\s*主人[\s,，:：]*", "", text)
    in_group = [al for m in members for al in aliases(m)]
    for name in sorted(NAMES, key=len, reverse=True):
        if any(al == name or name.startswith(al) for al in in_group):
            continue
        t = re.sub(r"@\s*" + re.escape(name), name, t)
    return re.sub(r"[ \t]{2,}", " ", t).strip()


def humanize(text, today):
    """手机 AnswerPolish 的近似：带钟点的机器时间、正文里的 2026-12-20 说成人话（括号里紧跟的出处日期不动）；没有来源的来源行去掉。"""
    def dt(m):
        y, mo, d, hh, mm = (int(x) for x in m.groups())
        day = datetime.date(y, mo, d)
        dd = (day - today).days
        lab = "今天" if dd == 0 else "明天" if dd == 1 else "后天" if dd == 2 else (f"{mo}月{d}日" if y == today.year else f"{y}年{mo}月{d}日")
        per = "早上" if hh < 9 else "上午" if hh < 12 else "中午" if hh < 13 else "下午" if hh < 18 else "晚上"
        h12 = hh if hh <= 12 else hh - 12
        return f"{lab}{per} {h12} 点" + (f" {mm} 分" if mm else "")
    t = re.sub(r"(20\d\d)-(\d\d)-(\d\d) (\d\d):(\d\d)", dt, text)
    t = re.sub(r"(?m)^\s*来源[:：][^\n]*(未提供|没有提供|没写|未注明|无具体|不详)[^\n]*$\n?", "", t)

    def d_only(m):
        o = max(t.rfind("（", 0, m.start()), t.rfind("(", 0, m.start()))
        c = max(t.rfind("）", 0, m.start()), t.rfind(")", 0, m.start()))
        if o > c and m.start() - o <= 2:
            return m.group(0)
        y, mo, d = (int(x) for x in m.groups())
        return f"{mo}月{d}日" if y == today.year else f"{y}年{mo}月{d}日"
    return re.sub(r"(?<![\d\-/.])(20\d\d)-(\d{1,2})-(\d{1,2})(?![\d:\-])", d_only, t)


INTERNAL = re.compile(r"回复里只说|不要说已经办好|系统核对|不要重复刚才的话|如实告诉主人")


def clean_reply(text, name):
    t = text.strip()
    for _ in range(2):
        for p in (f"【{name}】", f"{name}：", f"{name}:"):
            t = t[len(p):].strip() if t.startswith(p) else t
    t = re.sub(r"^已办好[:：]\s*(已作为提议|已放进小结)", r"\1", t)
    kept = "".join(s for s in re.split(r"(?<=[。！？!?\n])", t) if not INTERNAL.search(s))
    return re.sub(r"。{2,}", "。", kept).strip()


TRIVIAL = re.compile(r"^(好的?|好嘞|好滴|嗯+|哦+|噢+|ok|okay|收到|谢谢|多谢|谢了|知道了|明白了?|行|可以|没问题|辛苦了|哈+|👌|👍|🙏)[。！!~～.,，\s]*$", re.I)
NEEDS_REPLY = re.compile(r"[？?]|吗|呢|怎么|如何|帮我|帮忙|能不能|可不可以|要不要|该不该|安排|提醒|记一|记下|记得|查|多少|几点|几号|哪|什么|推荐|建议|看看")


def aliases(a):
    n = a["name"]
    out = [n]
    if len(n) >= 4:
        out.append(n[2:])
    if len(n) == 3:
        out.append(n[1:])
    return out


def mentions(text, members):
    count = {}
    for m in members:
        for al in aliases(m):
            count[al] = count.get(al, 0) + 1
    out = []
    for i, ch in enumerate(text):
        if ch != "@":
            continue
        after = text[i + 1:].lstrip()
        for m in members:
            if any((al == m["name"] or count.get(al) == 1) and after.startswith(al) for al in aliases(m)):
                if m["id"] not in out:
                    out.append(m["id"])
                break
    return out


def keyword_pick(text, members):
    sc = [(m, sum(1 for k in m["keywords"] if k and k in text)) for m in members]
    return [m["id"] for m, s in sorted([x for x in sc if x[1] > 0], key=lambda x: -x[1])[:2]]


def proposal_line(name, args):
    a = args or {}
    what = a.get("title") or a.get("items") or a.get("text") or a.get("front") or a.get("book") or a.get("merchant") or a.get("question") or a.get("value") or ""
    if name == "txn_add":
        what = f"{a.get('merchant', '')} {a.get('amount', '')} 元"
    when = a.get("due") or a.get("start") or ""
    what = re.sub(r"\s*\n\s*", "、", str(what).strip())  # 与 ProposalText 一致：一行
    return f"{LABEL.get(name, name)}：{what}" + (f"，{when}" if when else "")


def norm(s):
    return re.sub(r"[\s，。、：:；;！!？?（）()「」\"'·•\-]", "", s)


def same_shopping(a, b):
    """与 GroupRules.sameShopping 一致：短的那份有一半以上的东西在另一份里找得到（相同或互相包含）。"""
    def items(s):
        return [norm(t) for t in re.split(r"[、,，]", s) if len(norm(t)) >= 2]
    x, y = items(a), items(b)
    if not x or not y:
        return False
    small, big = (x, y) if len(x) <= len(y) else (y, x)
    hit = sum(1 for s in small if any(t == s or s in t or t in s for t in big))
    return hit * 2 >= len(small)
def same_proposal(a, b):
    """与 GroupRules.sameProposal 一致（相似度用 replay.matter_same，同手机 MatterSimilarity）。"""
    x, y = norm(a), norm(b)
    if not x or not y:
        return False
    if x == y or (len(x) >= 6 and x in y) or (len(y) >= 6 and y in x):
        return True
    ka, _, ca = a.partition("：")
    kb, _, cb = b.partition("：")
    ca, cb = ca.split("，")[0].strip(), cb.split("，")[0].strip()
    if not ca or not cb:
        return False
    if ka == "加进购物清单" and kb == "加进购物清单" and same_shopping(a.partition("：")[2], b.partition("：")[2]):
        return True
    timed = {"提醒", "记事项", "记日程"}
    same_kind = ka == kb or (ka in timed and kb in timed)
    return same_kind and (norm(ca) == norm(cb) or R.matter_same(ca, cb))


# ---------------------------------------------------------------- 通用检查
OPENING = re.compile(r"^(根据(资料|记录|你的)|以下是|好的[，,！!]|当然[，,！!]|没问题[，,！!]|收到[，,！!])")
OFFER = re.compile(r"(要不要我|需要的话|如果需要|需要我)[^。！？!?\n]{0,30}[？?。！!]?\s*$")
ISO = re.compile(r"20\d\d-\d\d-\d\d \d\d:\d\d")
CLAIM = re.compile(r"(已经?|我(已经?)?|都)(放进|记进|记下|记好|设好|建好|加进)|放进小结了")


def lint(answer, calls, group=False, members=None, author=None, round2_from=None):
    p = []
    a = answer.strip()
    if not a:
        return ["没回答"]
    if OPENING.search(a):
        p.append("开场套话")
    if OFFER.search(a):
        p.append("结尾提议")
    if ISO.search(a):
        p.append("时间写成 ISO 格式")
    q = len(re.findall(r"[？?]", a))
    if q > 1:
        p.append(f"问了 {q} 个问题")
    body = re.sub(r"[^。！？!?\n]*[？?]", "", a)
    if q >= 1 and len(norm(body)) < 25:
        p.append("只问不答")
    limit = 220 if group else 520
    if len(a) > limit:
        p.append(f"太长（{len(a)} 字）")
    if group:
        names_in = {m["name"] for m in members}
        for nm in re.findall(r"@\s*([\u4e00-\u9fa5]{2,6})", a):
            full = next((n for n in NAMES if n.startswith(nm) or nm.startswith(n) or n.endswith(nm)), None)
            if full and full not in names_in:
                p.append(f"@ 了不在群里的{full}")
            if round2_from and full == round2_from:
                p.append(f"又 @ 回{full}")
        if re.search(r"@[^。！？!?\n]{0,12}(帮忙核|核一下|汇总一下|你来报|你来说|你那边也|来接|你补充)", a):
            p.append("把事 @ 给同事")
        wrote = [c for c in calls if c[0] in WRITE_TOOLS]
        # 只看陈述句、不说别的同事的句子（「秘书已经记上了」「要我记进日历吗？」不算）
        stated = [x for x in re.split(r"(?<=[。！!\n])", a) if x.strip() and not re.search(r"[？?]", x) and not any(n in x for n in NAMES)]
        if any(CLAIM.search(x) for x in stated) and not wrote and not re.search(r"(没|不|还没|等你)[^。]{0,6}(放进|记)", a):
            p.append("说放进小结了却没调工具")
    return p


# ---------------------------------------------------------------- 跑单聊
def run_chat(row, today):
    os.environ["AGENT_ID"] = row["agent"]
    r = R.run_turn(row["q"], today, mocks=row.get("mocks"), history=row.get("history"))
    r["answer"] = humanize(r["answer"], today)
    calls = r["calls"]
    names = [c[0] for c in calls]
    ex = row.get("expect", {})
    probs = []
    for t in ex.get("tools", []):
        if t not in names:
            probs.append(f"应调 {t}")
    for t in ex.get("no_tools", []):
        if t in names:
            probs.append(f"不该调 {t}")
    if ex.get("text") and not re.search(ex["text"], r["answer"]):
        probs.append(f"回答不匹配 /{ex['text']}/")
    if ex.get("not_text") and re.search(ex["not_text"], r["answer"]):
        probs.append(f"回答不该有 /{ex['not_text']}/")
    lint_probs = lint(r["answer"], calls)
    if ex.get("allow_ask"):  # 复习时先只问一张卡：只问不答是对的
        lint_probs = [x for x in lint_probs if x != "只问不答"]
    probs += lint_probs
    return {"id": row["id"], "type": "chat", "agent": row["agent"], "q": row["q"], "answer": r["answer"],
            "calls": [[c[0], c[1]] for c in calls], "latency": round(r["latency"], 1), "problems": probs}


# ---------------------------------------------------------------- 跑群聊
def run_group(row, today):
    ids = list(dict.fromkeys(["chief"] + row["members"]))
    members = [TEAM[i] for i in ids]
    text = row["input"]
    hist_rows = row.get("history", [])
    transcript = [(h.split("：", 1)[0], h.split("：", 1)[1]) for h in hist_rows]  # (谁, 说了什么)；谁=主人 或 智能体 id
    # 谁说话
    at = mentions(text, members)
    if at:
        speakers, why = at[:3], "@"
    elif TRIVIAL.match(text.strip()):
        speakers, why = [], "应一声"
    else:
        asked = G.asked_by(text, hist_rows, ids)
        if asked:
            speakers, why = asked, "在回答同事的问题"
        else:
            sel, raw = G.selector(text, members, "\n".join(f"{'主人' if w == '主人' else TEAM[w]['name']}：{t[:80]}" for w, t in transcript[-6:]))
            if sel is None:
                speakers, why = keyword_pick(text, members) or ["chief"], "关键词兜底"
            elif not sel and NEEDS_REPLY.search(text):
                speakers, why = keyword_pick(text, members) or ["chief"], "选择器没挑人但要回"
            else:
                speakers, why = sel, "选择器"
    orig = R.system_prompt
    msgs, proposals = [], []

    def said():
        return "\n".join(f"【{m['name']}】{m['text']}" for m in msgs)

    def one(sid, note=None, round2_from=None):
        rules = G.group_rules("评测群", members, sid) + (("\n" + note) if note else "")
        R.system_prompt = lambda q, hits, now, _r=rules: orig(q, hits, now) + "\n\n" + _r
        os.environ["AGENT_ID"] = sid
        hist = []
        for who, t in transcript:
            role, content = ("user", "主人：" + t) if who == "主人" else (("assistant", t) if who == sid else ("user", f"【{TEAM[who]['name']}】{t}"))
            if hist and hist[-1][0] == "user" and role == "user":
                hist[-1][1] += "\n" + content
            else:
                hist.append([role, content])
        mocks = dict(row.get("mocks", {}))
        mocks.update({t: G.PROPOSED for t in WRITE_TOOLS})
        r = R.run_turn(text, today, mocks=mocks, history=hist, prefetch=False, group=True)
        R.system_prompt = orig
        name = TEAM[sid]["name"]
        wrote = [c for c in r["calls"] if c[0] in WRITE_TOOLS]
        for c in wrote:
            proposals.append((proposal_line(c[0], c[1]), sid))
        cleaned = R.strip_trailing_offer(tidy_mentions(clean_reply(humanize(r["answer"], today), name), members))
        quiet = is_quiet(cleaned) or any(near_duplicate(m["text"], cleaned) for m in msgs)
        ans = "" if quiet else cap_sentences(cleaned)
        if not ans and wrote and not quiet:
            ans = "放进小结了。"
        if ans:
            msgs.append({"who": sid, "name": name, "text": ans, "calls": [[c[0], c[1]] for c in r["calls"]],
                         "problems": lint(ans, r["calls"], group=True, members=members, author=sid, round2_from=round2_from)})
        else:
            quiet_ones.append(name + (f"（说了「{cleaned.strip()[:20]}」）" if is_quiet(cleaned) else "（和前面的重复，没发）"))

    quiet_ones = []
    # 第 1 轮：一位一位说，后说的看得见前面的（同 GroupHost）；大总管和同事一起时放最后
    ordered = sorted(speakers, key=lambda s: 1 if (s == "chief" and len(speakers) > 1) else 0)
    for sid in ordered:
        note = None if not msgs else f"主人这句话之后，同事们已经回答：\n{said()}\n不要重复上面说过的；同事已经放进小结的事不要再提，也不要换个方式（记档案、记事项、设提醒）再提一遍；只补充你分管的部分，没有要补充的，只回复「（无）」。"
        one(sid, note=note)
    spoken = set(speakers)
    called = []
    for m in list(msgs):
        for cid in handoffs(m["text"], members):
            if cid not in spoken and cid != m["who"] and cid not in [c[0] for c in called]:
                called.append((cid, m["who"]))
    for cid, frm in called[:2]:  # 第 2 轮
        one(cid, note=f"主人这句话之后，同事们已经回答：\n{said()}\n{TEAM[frm]['name']}在群里 @ 了你，接着说你分管的那部分，不要重复上面说过的；不要再 @ 别人。没有要补充的，只回复「（无）」。", round2_from=TEAM[frm]["name"])
    kept = []
    for line, sid in proposals:
        if not any(same_proposal(k[0], line) for k in kept):
            kept.append((line, sid))
    # 群里的整体检查
    ex = row.get("expect", {})
    probs = []
    spoke = [m["who"] for m in msgs]
    for s in ex.get("speakers", []):
        if s not in spoke:
            probs.append(f"{TEAM[s]['name']}应该说话")
    for s in ex.get("no_speakers", []):
        if s in spoke:
            probs.append(f"{TEAM[s]['name']}不该说话")
    if ex.get("max_speakers") is not None and len(set(spoke)) > ex["max_speakers"]:
        probs.append(f"说话的有 {len(set(spoke))} 位，最多 {ex['max_speakers']}")
    if ex.get("silent") and msgs:
        probs.append("应该没人接话")
    if ex.get("summary_min") is not None and len(kept) < ex["summary_min"]:
        probs.append(f"小结 {len(kept)} 件，至少 {ex['summary_min']}")
    if ex.get("summary_max") is not None and len(kept) > ex["summary_max"]:
        probs.append(f"小结 {len(kept)} 件，最多 {ex['summary_max']}")
    alltext = "\n".join(m["text"] for m in msgs)
    if ex.get("text") and not re.search(ex["text"], alltext):
        probs.append(f"群里没人说到 /{ex['text']}/")
    if ex.get("not_text") and re.search(ex["not_text"], alltext):
        probs.append(f"群里不该有 /{ex['not_text']}/")
    for i in range(len(msgs)):
        for j in range(i + 1, len(msgs)):
            a, b = norm(msgs[i]["text"]), norm(msgs[j]["text"])
            ga = {a[k:k + 3] for k in range(len(a) - 2)}
            gb = {b[k:k + 3] for k in range(len(b) - 2)}
            if ga and gb and len(ga & gb) / min(len(ga), len(gb)) > 0.45:
                probs.append(f"{msgs[i]['name']}和{msgs[j]['name']}说的差不多")
    for m in msgs:
        probs += [f"{m['name']}：{x}" for x in m["problems"]]
    return {"id": row["id"], "type": "group", "members": ids, "input": text, "speakers": speakers, "why": why,
            "messages": msgs, "quiet": quiet_ones, "summary": [f"{l} · {TEAM[s]['name']}" for l, s in kept], "problems": probs}


def to_md(res):
    out = []
    for r in res:
        flag = "✅" if not r["problems"] else "⚠️ " + "；".join(r["problems"])
        if r["type"] == "chat":
            calls = "、".join(c[0] for c in r["calls"]) or "无"
            out.append(f"### {r['id']}（{TEAM[r['agent']]['name']}）{flag}\n\n**问**：{r['q']}\n\n**工具**：{calls}（{r['latency']}s）\n\n{r['answer']}\n")
        else:
            lines = [f"### {r['id']}（群：{'、'.join(TEAM[i]['name'] for i in r['members'])}）{flag}", "", f"**主人**：{r['input']}", "", f"发言：{[TEAM[s]['name'] for s in r['speakers']]}（{r['why']}）", ""]
            for m in r["messages"]:
                lines.append(f"- **{m['name']}**：{m['text']}（工具：{'、'.join(c[0] for c in m['calls']) or '无'}）")
            if r.get("quiet"):
                lines.append("- （没发言：" + "、".join(r["quiet"]) + "）")
            if r["summary"]:
                lines.append("")
                lines.append("**小结**：" + "；".join(r["summary"]))
            out.append("\n".join(lines) + "\n")
    return "\n".join(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--file", default=os.path.join(ROOT, "evals/agents/quality.jsonl"))
    ap.add_argument("--only")
    ap.add_argument("--out", default=os.path.join(ROOT, "..", ".agents", "tasks", "quality"))
    ap.add_argument("--today", default="2026-11-01")
    ap.add_argument("--tag", default=time.strftime("%H%M%S"))
    a = ap.parse_args()
    today = datetime.date.fromisoformat(a.today)
    rows = [json.loads(l) for l in open(a.file, encoding="utf-8") if l.strip() and not l.startswith("//")]
    if a.only:
        rows = [r for r in rows if re.search(a.only, r["id"])]
    os.makedirs(a.out, exist_ok=True)
    res = []
    for row in rows:
        t0 = time.time()
        try:
            r = run_chat(row, today) if row["type"] == "chat" else run_group(row, today)
        except Exception as e:  # 一条出错不影响其他条
            r = {"id": row["id"], "type": row["type"], "agent": row.get("agent", "chief"), "q": row.get("q", row.get("input")), "answer": "",
                 "calls": [], "latency": 0, "members": row.get("members", []), "input": row.get("input", ""), "speakers": [], "why": "",
                 "messages": [], "summary": [], "problems": [f"异常：{e}"]}
        res.append(r)
        print(f"{'OK ' if not r['problems'] else 'NG '} {r['id']:<22} {time.time() - t0:5.1f}s  {'；'.join(r['problems'])[:150]}", flush=True)
    base = os.path.join(a.out, f"run-{a.tag}")
    with open(base + ".jsonl", "w", encoding="utf-8") as f:
        for r in res:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    open(base + ".md", "w", encoding="utf-8").write(to_md(res))
    ok = sum(1 for r in res if not r["problems"])
    print(f"== 没问题 {ok}/{len(res)}；记录 {base}.md")


if __name__ == "__main__":
    main()
