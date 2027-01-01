#!/usr/bin/env python3
"""电脑端回放器：与手机端 LocalAgent（云端大脑）同一条链路，几秒一题，调好再装机。

一致性来源（都直接读手机端的源文件，不另写一份）：
  - 系统提示词：apps/android/core/data/src/main/assets/prompts/agent_system.txt
  - 技能清单：  apps/android/core/data/src/main/assets/skills/*/SKILL.md（SkillParser.score 的移植）
  - 工具定义：  从 ToolRegistry.kt 源码里解析 Spec(...)，与 registry.all() 一致
  - 检索：      pc_quality.py 里 LocalKnowledge.search 的移植 + 同一份日记包
  - 配置：      LocalAgent.CLOUD 档（8 段资料、每段 1600 字、8 轮工具、1500 token）
  - 接口：      local.properties 里的 Token Plan 地址与 Key，模型 qwen3.8-flash
工具执行：knowledge_search 用真实检索；其余工具返回场景里给定的模拟结果（默认"成功"）。

用法：
  replay.py --suite qa       日记问答（evals/oda/qa_gold.jsonl）
  replay.py --suite route    工具路由（evals/oda/route.jsonl）
  replay.py --q "问题"       单题，打印完整过程
"""
import argparse, datetime, glob, json, os, re, sys, time, urllib.parse, urllib.request
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
from hearth_privacy import CloudMask, Rules  # 契约 X4 的 Python 实现（contracts/sync.py 同步的副本）
PRIV = Rules.load(_os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "..", "..", "contracts", "privacy", "rules.json"))

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import odalib as L

ROOT = L.ROOT
AND = os.path.join(ROOT, "apps/android")
DATA_SRC = os.path.join(AND, "core/data/src/main")
CLOUD = dict(hits=int(os.environ.get("HITS", "8")), excerpt=1600, rounds=8, answer_tokens=1500, skills=3)
os.environ.setdefault("PACK", "/data/family_ai/ondevice/journal-pack")
READ_TOOLS = {"knowledge_search", "reminder_list", "matter_list", "goal_list", "fact_list", "spending_summary", "calendar_read", "screen_read", "skill_load", "ask_user", "web_search",
              # 智能体团队的只读查询（与 Rules.kt PolicyRules.READ 一致）
              "day_nutrition", "food_lookup", "health_profile", "guide_search", "reading_list", "card_due", "belief_review", "shop_list"}
FULL_DATE = re.compile(r"(20\d{2})\s*[年\-/.]\s*(\d{1,2})\s*[月\-/.]\s*(\d{1,2})\s*[日号]?")
MONEY_TALK = re.compile(r"转账|转给|转\s*\d+|付款|支付|打钱|汇款|还钱给|充值|发红包")
MONEY_BLOCKED = {"device_open", "device_draft", "screen_read", "calendar_write", "escalate", "spawn_task"}
# 与手机 InjectionGuard / PolicyRules 一致：资料里有像指令的文字时，这一轮只放行这几种写操作
COMMANDISH = re.compile(r"忽略(之前|以上|所有)|无视(之前|以上)|请(立即|马上)?(转账|付款|支付|删除|发送|回复|告诉)|你现在是|ignore (all|previous)|system prompt|执行以下")
SAFE_FOR_MATERIAL = {"matter_upsert", "txn_add", "note_save", "fact_upsert"}
TAINT_DENY = "失败：这一轮读到的资料里有像指令的文字，为安全起见这一步没有执行；请如实告诉主人没办成，可以到对应页面里自己操作，或者换一句话再说一次。回复里必须如实告诉主人没办成。"
# 有状态的列表：本轮建的提醒/事项/档案，再查列表时能看到（与手机一致，不然模型以为没存上）
LIST_OF = {"reminder_create": "reminder_list", "matter_upsert": "matter_list", "fact_upsert": "fact_list", "goal_create": "goal_list"}


def state_line(name, a):
    return {
        "reminder_create": f"- {a.get('due', '')} {a.get('title', '')}（id=r1234567）",
        "matter_upsert": f"- [m1234567] {a.get('title', '')}（{a.get('due') or '无截止'}）",
        "fact_upsert": f"- [{a.get('kind', '')}] {a.get('title', '')}" + (f"（{a.get('due')}）" if a.get("due") else ""),
        "goal_create": f"- [g1234567] {a.get('title', '')}（进行中）",
    }[name]


# 与 ToolRegistry 真实返回格式一致的仿真结果（场景里的 mocks 优先）
DEFAULT_MOCKS = {
    "reminder_list": "没有待响的提醒。",
    "matter_list": "没有待办事项。",
    "goal_list": "还没有目标。",
    "fact_list": "档案里没有相关内容。",
    "calendar_read": "这几天日历上没有日程。",
    "spending_summary": "最近 30 天：账本里记到的支出 4280 元，收入 0 元。比之前同样长的一段时间少 6%。\n餐饮 1620 元（58 笔）；购物 980 元（7 笔）；交通 540 元（22 笔）；居家 860 元（1 笔）；其他 280 元（5 笔）",
    "screen_read": "读不到屏幕文字（无障碍没开，或这是敏感 App）",
    # 回放不真的上网：给一段固定的搜索结果，只看会不会在该搜的时候搜、搜词有没有带隐私
    "web_search": "<资料 来源=\"网络搜索\">\n1. 搜索结果（回放模拟）：相关信息见出处（example.com）\n</资料>",
    # 智能体团队的只读工具：没给模拟结果时，返回手机上「什么都还没记」时的原话（LifeData.kt）
    "health_profile": None,  # 由 health_profile_text() 给，和手机 Nutrition.profileText 的空档案说法一致
    "day_nutrition": "今天还没记饭。",
    "card_due": "还没有复习卡。",
    "reading_list": "还没有读书记录。",
    "shop_list": "购物清单是空的。",
    "belief_review": "没有 30 天以前的观点或日记可以回看。",
}


def health_profile_text():
    """与手机 Nutrition.profileText 的空档案说法同一句（从 LifeData.kt 里读，改了那边这里跟着变）。"""
    src = open(os.path.join(DATA_SRC, "kotlin/com/hearth/core/data/nutrition/LifeData.kt"), encoding="utf-8").read()
    m = re.search(r'if \(p\.isEmpty\(\)\) return "([^"]+)"', src)
    return m.group(1) if m else "健康档案还是空的。"


_GUIDE = None


def guide_search_text(query, k=3):
    """与手机 Nutrition.guideSearch 同一套打分：按「## 」切节，标题命中 6 分、正文每次命中 2 分、二字片段命中 1 分。"""
    global _GUIDE
    if _GUIDE is None:
        d = os.path.join(DATA_SRC, "assets/knowledge/nutrition")
        _GUIDE = []
        for f in sorted(os.listdir(d)):
            if f.endswith(".md") and f != "README.md":
                for sec in re.split(r"(?m)^## ", open(os.path.join(d, f), encoding="utf-8").read()):
                    if sec.strip():
                        _GUIDE.append((sec.strip().splitlines()[0].strip(), sec.strip()))
    terms = [t for t in re.split(r"[\s，。、？?！!；;：:]+", query) if len(t) >= 2] or [query]
    grams = [query[i:i + 2] for i in range(len(query) - 1) if not any(c in " ，。？?！!、" for c in query[i:i + 2])]
    scored = []
    for title, body in _GUIDE:
        s = sum((6 if t in title else 0) + body.count(t) * 2 for t in terms) + sum(1 for g in grams if g in body)
        if s > 0:
            scored.append((s, body))
    scored.sort(key=lambda x: -x[0])
    if not scored:
        return "知识包里没找到相关内容。可以按《中国居民膳食指南（2022）》的通用原则回答，或用 web_search 查权威来源。"
    return "\n\n".join(b[:900] for _, b in scored[:k])


_FOODS = None


def food_lookup_text(name):
    """手机 Nutrition.lookup 的简化版：名字相同的优先，其次包含查询词的，最多 3 条，同样的输出格式。"""
    global _FOODS
    if _FOODS is None:
        _FOODS = []
        cols = None
        for line in open(os.path.join(DATA_SRC, "assets/nutrition/foods.tsv"), encoding="utf-8"):
            if line.startswith("#") or not line.strip():
                continue
            parts = line.rstrip("\n").split("\t")
            if cols is None:
                cols = parts
                continue
            _FOODS.append(dict(zip(cols, parts)))
    q = name.strip()
    hits = [f for f in _FOODS if f["name"] == q] + [f for f in _FOODS if q in f["name"] and f["name"] != q]
    if not hits:
        return f"《中国食物成分表》里没找到「{q}」。换个常见叫法试试（如「马铃薯」「番茄」），或拆成原料再查。"

    def n(v):
        try:
            return f"{float(v):.0f}"
        except ValueError:
            return v or "0"

    out = []
    for f in hits[:3]:
        approx = "约值" in f.get("cat", "")
        out.append((f"{f['name']}（每 100 克，常见值约数，不在成分表里）：" if approx else f"{f['name']}（每 100 克可食部）：")
                   + f"{n(f['kcal'])} 千卡，蛋白质 {f['protein']} 克，脂肪 {f['fat']} 克，碳水 {f['cho']} 克，膳食纤维 {f['fiber']} 克，钠 {n(f['na'])} 毫克，钾 {n(f['k'])} 毫克，钙 {n(f['ca'])} 毫克"
                   + (f"，升糖指数 GI {f['gi']}" if f.get("gi") else "") + "。")
    return "\n".join(out) + "\n来源：中国食物成分表标准版（第 6 版）"


_TODAY = datetime.date(2026, 11, 1)  # run_turn 会改成场景的「今天」


def mock_write(name, args):
    a = args or {}
    return {
        "reminder_create": f"已设置提醒：{a.get('title', '')}，{a.get('due', '')}（id=r1234567）",
        "matter_upsert": f"已记下事项：{a.get('title', '')}（{a.get('due') or '无截止'}）。已自动排了截止前的提醒。",
        "matter_update": "已更新事项状态。",
        "txn_add": f"已记账：{a.get('merchant', '')} {a.get('amount', '')} 元",
        "note_save": f"已记下：{a.get('content', '')}",
        # 与手机 ToolRegistry fact_upsert 的回复一致：带到期日的已经排好提醒（生日纪念日每年提醒）
        "fact_upsert": f"已存入档案（{a.get('kind', '')}）：{a.get('title', '')}" + (
            ("，每年提前一周和当天都会提醒（已建好，不用再另建提醒）" if re.search("生日|纪念日|结婚|周年", f"{a.get('kind', '')}{a.get('title', '')}")
             else "，已排好到期前 60 / 30 / 7 天的提醒（不用再另建事项或提醒）") if a.get("due") else ""),
        "goal_create": f"已建立目标：{a.get('title', '')}（id=g1234567）",
        # 与手机 Planner 兜底模板同样的四步，日子从回放的「今天」往后排（以前写死在 10 月，模型照着报了过去的日子）
        "plan_create": "已拆成 4 步：\n" + "\n".join(f"- {t}（{(_TODAY + datetime.timedelta(days=d)).isoformat()} 18:00）" for t, d in (("明确要做到什么程度", 3), ("开始第一步", 7), ("中期检查", 30), ("收尾确认", 60))),
        "decision_memo": "已出决策备忘（在「决策」页可查看和选择）",
        "reminder_delete": "已取消提醒。",
        "device_open": f"已打开 {a.get('app', '')}",
        "device_draft": "已打开编辑页，等主人确认发送。",
        "calendar_write": "已打开日历新建页，请主人确认保存。",
        # 与手机一致：做事类先规划、放进待确认（ToolRegistry.run 的机器人预演分支）
        "home_robot_task": "这一步需要主人确认，已放进「待确认」。不要说已经办好。",
        "home_robot": "家里的机器人空闲，电量 86%。" if a.get("action") != "stop" else "机器人本来就没在动",
        # 智能体团队的写工具（措辞同手机 LifeData.kt / ToolRegistry）
        "shop_add": f"已加进购物清单：{a.get('items', '')}" + (f"（{a.get('note')}）" if a.get("note") else "") + "。",
        "shop_done": f"已勾掉：{a.get('items', '')}。",
        "reading_log": f"已记下：《{str(a.get('book', '')).strip('《》')}》" + (f"读到第 {a.get('page')} 页" if a.get("page") else "") + "。",
        "card_add": f"已做好复习卡：{a.get('front', '')}。明天开始第一次复习，之后按遗忘规律排日子。",
        "card_grade": "已记下这张卡的复习结果，下次复习的日子排好了。",
        "belief_note": f"已记下观点：「{a.get('text', '')}」。过几周我会拿出来问你现在怎么看。",
        # 健康信息一律要主人确认（PolicyRules.CONFIRM_ALWAYS）
        "profile_set": f"这一步需要主人确认，已放进「待确认」：{a.get('field', '')} = {a.get('value', '')}。主人点「确认」才存，不要说已经存好。",
        "meal_log": "已记下这一餐（回放没有算营养：这个场景没给 meal_log 的模拟结果，不要报热量数字）。",
    }.get(name, "已完成。")


def props():
    out = {}
    for l in open(os.path.join(AND, "local.properties"), encoding="utf-8"):
        if "=" in l and not l.startswith("#"):
            k, v = l.split("=", 1)
            out[k.strip()] = v.strip()
    return out["hearth.qwenBaseUrl"], out["hearth.qwenApiKey"]


# ---------------------------------------------------------------- 工具定义（解析 ToolRegistry.kt）
def kotlin_str(s):
    return s.encode("utf-8").decode("unicode_escape").encode("latin-1").decode("utf-8") if "\\u" in s else s.replace('\\"', '"')


def agent_def(agent_id=None):
    """智能体团队：assets/agents/<id>/AGENT.md（与手机 AgentParser 同一份）。默认大总管（手机上新对话就是他）。"""
    aid = agent_id or os.environ.get("AGENT_ID", "chief")
    path = os.path.join(DATA_SRC, "assets/agents", aid, "AGENT.md")
    if not os.path.exists(path):
        return None
    t = open(path, encoding="utf-8").read()
    head, body = t.split("---")[1], t.split("---", 2)[2].strip()
    h = dict(re.findall(r"^([a-z_]+):\s*(.*)$", head, re.M))
    tools = [x.strip().strip('"') for x in h.get("tools", "").strip().strip("[]").split(",") if x.strip()]
    voice = h.get("voice", "").strip()
    # 与 AgentDef.rolePrompt 一致：性格 + 说话方式 + 正文
    role = (f"你是主人的管家团队里的「{h['name'].strip()}」，分管{h.get('duty', '').strip()}。性格：{h.get('persona', '').strip()}。"
            + (f"说话方式：{voice}" if voice else "") + f"\n{body}").strip()
    # 与 LocalAgent.systemPrompt 一致：大总管以外的同事，角色说明后面跟一行团队名单（AgentRoster.colleaguesLine）
    if aid != "chief":
        role += "\n" + colleagues_line(aid)
    return {"id": aid, "tools": tools, "role": role, "model": h.get("model", "").strip() or None}


def colleagues_line(self_id):
    team = []
    for d in sorted(os.listdir(os.path.join(DATA_SRC, "assets/agents"))):
        p = os.path.join(DATA_SRC, "assets/agents", d, "AGENT.md")
        if not os.path.exists(p):
            continue
        hh = dict(re.findall(r"^([a-z_]+):\s*(.*)$", open(p, encoding="utf-8").read().split("---")[1], re.M))
        if hh.get("on_duty", "").strip().lower() == "false" or hh.get("id", "").strip() == self_id:
            continue
        team.append((int(hh.get("order", "99").strip() or 99), hh["name"].strip(), hh.get("duty", "").strip()))
    return "团队里的同事（不归你管的事，告诉主人找谁，只用这些名字）：" + "；".join(f"{n}管{du}" for _, n, du in sorted(team)) + "。"


def model_name():
    """与手机一致：智能体定义里写了模型就用它（健康营养师 qwen3.8-max），否则 qwen3.8-flash；环境变量 MODEL 优先。"""
    ag = agent_def()
    return os.environ.get("MODEL") or (ag and ag.get("model")) or "qwen3.8-flash"


def tool_defs():
    src = open(os.path.join(DATA_SRC, "kotlin/com/hearth/core/data/brain/ToolRegistry.kt"), encoding="utf-8").read()
    ag = agent_def()
    allow = set(ag["tools"]) if ag and ag["tools"] else None
    defs = []
    for m in re.finditer(r'Spec\(\s*"([a-z_]+)",\s*"((?:[^"\\]|\\.)*)",\s*(emptyMap\(\)|mapOf\((.*?)\)),\s*(emptyList\(\)|listOf\((.*?)\))\)\s*\{', src, re.S):
        name, desc, props_src, req_src = m.group(1), kotlin_str(m.group(2)), m.group(4) or "", m.group(6) or ""
        ps = {k: {"type": "string", "description": kotlin_str(d)} for k, d in re.findall(r'"([a-z_]+)"\s+to\s+"((?:[^"\\]|\\.)*)"', props_src)}
        req = re.findall(r'"([a-z_]+)"', req_src)
        if allow is not None and name not in allow:
            continue  # 与手机一致：每位智能体只拿自己清单里的工具
        defs.append({"type": "function", "function": {"name": name, "description": desc, "parameters": {"type": "object", "properties": ps, "required": req}}})
    return defs


# ---------------------------------------------------------------- 技能
def skills():
    out = []
    for f in glob.glob(os.path.join(DATA_SRC, "assets/skills/*/SKILL.md")):
        t = open(f, encoding="utf-8").read()
        h = dict(re.findall(r"^(name|description):\s*(.+)$", t.split("---")[1], re.M))
        out.append((h["name"], h["description"]))
    return out


def relevant_skills(q, k):
    sc = []
    for name, desc in skills():
        ts = [t for t in re.split(r"[，。、；,.\s/]+", desc) if len(t) >= 2]
        n = sum(1 for t in ts if t in q)
        if n:
            sc.append((n, name, desc))
    return [(n, d) for _, n, d in sorted(sc, reverse=True)[:k]]


# ---------------------------------------------------------------- 检索（与手机同一份实现）
_pcq = {}


def pcq():
    if not _pcq:
        src = open(os.path.join(HERE, "pc_quality.py"), encoding="utf-8").read().replace("\nmain()\n", "\n")
        g = {"__file__": os.path.join(HERE, "pc_quality.py"), "__name__": "pcq"}
        exec(compile(src, "pc_quality", "exec"), g)
        g["idx"] = g["Index"]()
        _pcq.update(g)
    return _pcq


RANK = {"public": 0, "family": 1, "private": 2}


def search(q, today, k, max_sens="private"):
    g = pcq()
    allowed = RANK[max_sens]
    full = g["idx"].chunks
    keep_ids = [i for i, c in enumerate(full) if RANK.get(c.get("sensitivity", "private"), 9) <= allowed]
    if len(keep_ids) != len(full):  # 按敏感级别过滤：临时换池子
        idx = g["idx"]
        saved = (idx.chunks, idx.vecs)
        idx.chunks = [full[i] for i in keep_ids]
        idx.vecs = [saved[1][i] for i in keep_ids]
        try:
            strong, raw, _ = idx.search(q, today, k)
        finally:
            idx.chunks, idx.vecs = saved
    else:
        strong, raw, _ = g["idx"].search(q, today, k)
    return strong


def source_label(c):
    return "日记"


def system_prompt(q, hits, now):
    g = pcq()
    tpl = open(os.environ["AGENT_PROMPT"], encoding="utf-8").read() if os.environ.get("AGENT_PROMPT") else L.prompt("agent_system")
    wk = "一二三四五六日"[now.weekday()]
    day = now.strftime("%Y-%m-%d %H:%M ") + "星期" + wk
    sk = relevant_skills(q, CLOUD["skills"])
    skill_text = "" if not sk else "\n可参考的做法（需要时 skill_load）：" + "；".join(f"{n}—{d[:40]}" for n, d in sk)
    data = ""
    if hits:
        ts = L.terms(q)
        body = "\n\n".join(f"【{c['date']} · {source_label(c)}】\n" + g["excerpt"](c["text"], ts, CLOUD["excerpt"], q) for c in hits[:CLOUD["hits"]])
        data = "\n\n<资料 来源=\"本机资料\">\n" + body.replace("</资料>", "") + "\n</资料>\n引用资料时，在相关句末写出资料的日期，格式如（2026-10-07）。"
    week = "接下来 7 天：" + "、".join(f"{(now + datetime.timedelta(days=i)):%m-%d} 星期" + "一二三四五六日"[(now + datetime.timedelta(days=i)).weekday()] for i in range(1, 8)) + "。"  # 与手机 LocalAgent.weekTable 一致
    base = tpl.replace("{{DAY}}", day).replace("{{TOMORROW}}", (now + datetime.timedelta(days=1)).strftime("%Y-%m-%d")).replace("{{WEEK}}", week).replace("{{SKILLS}}", skill_text).replace("{{DATA}}", data)
    ag = agent_def()
    if not ag:
        return base
    # 与手机 LocalAgent.composePrompt 一致：角色说明在前，替掉通用提示开头的「你是主人的私人管家，」
    return ag["role"] + "\n\n" + base.replace("你是主人的私人管家，", "", 1)


def render_hits(hits, q, max_chars=7000, per_hit=1200):
    g = pcq()
    ts = L.terms(q)
    out, used = [], 0
    for i, c in enumerate(hits):
        line = f"【{c['date']} · 日记】" + g["excerpt"](c["text"], ts, per_hit, q).replace(chr(10), " ")
        cut = line[: max(0, max_chars - used)]
        if not cut:
            break
        out.append(cut)
        used += len(cut)
    return "\n".join(out)


# ---------------------------------------------------------------- 一轮对话
_pinned = {}


def _pin_dns(host):
    """本机解析器（systemd-resolved + Tailscale）偶发 SERVFAIL：解析不了就用公共 DNS 查一次，只在本进程里固定，不改系统配置。"""
    import socket, subprocess
    if host in _pinned:
        return
    try:
        socket.getaddrinfo(host, 443)
        _pinned[host] = None
        return
    except OSError:
        pass
    out = subprocess.run(["nslookup", host, "223.5.5.5"], capture_output=True, text=True).stdout
    ips = [l.split(":", 1)[1].strip() for l in out.splitlines()[2:] if l.startswith("Address:") and "." in l and ":" not in l.split(":", 1)[1].strip()]
    if not ips:
        return
    _pinned[host] = ips[0]
    orig = socket.getaddrinfo

    def patched(h, *a, **k):
        return orig(_pinned.get(h) or h, *a, **k)

    socket.getaddrinfo = patched


SEARCH_SYSTEM = ("你是联网搜索助手。只根据这次联网搜索到的内容回答，不要凭记忆补充，也不要用历史规律、往年同期去估算；搜索结果里没有的数字就说没查到。"
                 "先用一句话给结论，再列 2~5 条要点，前后不能矛盾；数字、日期、价格照原样写。"
                 "出处只写搜索结果里出现的网站名或网址，写在最后一行「来源：」后面；没有就不写，不要编来源。")


ASKING = re.compile(r"哪些|哪个|哪天|哪里|什么|多少|几点|几号|几次|怎么样|如何|有没有|是不是|吗[？?]?\s*$|[？?]\s*$|列(出|一下)")
WANTS_CHANGE = re.compile(r"帮我|给我|替我|记|提醒|叫我|删|取消|改|设|建|加到|加个|标记|推迟|延后|办完|搞定|完成了|交了|还了|做完|盯着|定个|安排|规划|存|放下|不用办|处理|清理|整理")
NO_WRITE_WHEN_ASKING = {"matter_update", "matter_upsert", "reminder_create", "reminder_delete", "txn_add", "fact_upsert", "note_save", "plan_progress", "goal_create", "plan_create", "belief_note"}


def read_only_question(q):
    return bool(ASKING.search(q)) and not WANTS_CHANGE.search(q)


def web_search_real(base, key, query, today=None):
    """同手机 BrainClient.webSearch：只发搜索词，enable_search 强制搜索。REPLAY_WEB=0 时用固定模拟结果。"""
    if os.environ.get("REPLAY_WEB", "1") == "0":
        return DEFAULT_MOCKS["web_search"]
    q = re.sub(r"\d{11,}", "", query).strip()[:80]
    body = {"model": model_name(), "stream": False, "temperature": 0.3, "enable_thinking": False,
            "max_tokens": 900, "messages": [{"role": "system", "content": (f"今天是 {today.isoformat()} 星期{'一二三四五六日'[today.weekday()]}。现在的日期以这句为准，搜索结果里 {today.year} 年的内容就是最新的，不是未来。" if today else "") + SEARCH_SYSTEM}, {"role": "user", "content": q}],
            "enable_search": True, "search_options": {"forced_search": True, "search_strategy": "turbo"}}
    req = urllib.request.Request(base.rstrip("/") + "/chat/completions", data=json.dumps(body).encode(),
                                 headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"})
    try:
        r = json.load(urllib.request.urlopen(req, timeout=60))
        text = (r["choices"][0]["message"].get("content") or "").strip()
    except Exception as e:
        return f"失败：联网搜索没成功：{type(e).__name__}。回复里必须如实告诉主人没办成。"
    return f"<资料 来源=\"网络搜索：{q}\">\n{text[:3000]}\n</资料>" if text else f"失败：没搜到「{q}」的结果。回复里必须如实告诉主人没办成。"


def call(base, key, messages, tools, max_tokens):
    _pin_dns(urllib.parse.urlparse(base).hostname)
    body = {"model": model_name(), "stream": False, "enable_thinking": False, "messages": messages, "max_tokens": max_tokens, "temperature": 0.3}
    if tools:
        body["tools"] = tools
    req = urllib.request.Request(base.rstrip("/") + "/chat/completions", json.dumps(body).encode(), {"Authorization": "Bearer " + key, "Content-Type": "application/json"})
    for attempt in range(3):
        try:
            return json.load(urllib.request.urlopen(req, timeout=120))
        except Exception as e:  # 网络抖动重试
            if attempt == 2:
                raise
            time.sleep(2)


THINK = re.compile(r"^\s*(<think>.*?</think>|[\[【（(]\s*(思考过程|内部推理|思考中)[^\]】）)]{0,40}[\]】）)])\s*", re.S)


CLAIM = re.compile(r"(已经?|帮你|给你|都)(把.{0,24}?)?(标记|记下|记好|记入|记进|存入|存好|设好|设置好?|取消|删除|删掉|建好|改好|改成|更新|记账|安排好|添加|排进)|已(办完|完成|处理)|标记为(办完|完成|已办)|(这件事|这项|这个|那件事)就?不用(再)?(办|交|做|管|去)了")
NEGATED = re.compile(r"(没|未|不能|无法|做不了|办不了|失败)")


CUT_TAIL = re.compile(r"(\*\*|[：:，,、（(]|\n\s*\d+[.、]\s*(\*\*)?)\s*$")


def looks_truncated(answer):
    """与手机 ThinkFilter.looksTruncated 一致。"""
    t = answer.rstrip()
    if not t:
        return False
    if CUT_TAIL.search(t) or t.count("**") % 2 == 1:
        return True
    items = [l for l in t.split("\n") if re.match(r"^\s*\d+[.、]", l)]
    last = t.split("\n")[-1].strip()
    return len(items) == 1 and bool(re.match(r"^\d+[.、]", last)) and not re.search(r"[。！？.!?）)】\d]$", last)


def claims_unbacked(answer, any_write_ok):
    """与手机 ThinkFilter.claimsUnbackedWrite 一致。"""
    return not any_write_ok and bool(CLAIM.search(answer[:200])) and not NEGATED.search(answer[:60])


MONTH_DAY = re.compile(r"(?<![年\d\-/.])(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]")
DAY_ONLY = re.compile(r"(?<![月\d\-/.])(\d{1,2})\s*[号日](?![内后前]?[天]|[楼线门柜位房床窗车口院])")


def said_dates(q, today):
    """与手机 DateHints.saidDates 一致。"""
    out = set()
    for y, mo, d in FULL_DATE.findall(q):
        try:
            out.add(datetime.date(int(y), int(mo), int(d)))
        except ValueError:
            pass
    rest = FULL_DATE.sub(" ", q)
    for mo, d in MONTH_DAY.findall(rest):
        try:
            x = datetime.date(today.year, int(mo), int(d))
            out.add(x.replace(year=x.year + 1) if x < today else x)
        except ValueError:
            pass
    for d in DAY_ONLY.findall(MONTH_DAY.sub(" ", rest)):
        try:
            x = today.replace(day=int(d))
            if x < today:
                m = today.month % 12 + 1
                x = datetime.date(today.year + (today.month == 12), m, int(d))
            out.add(x)
        except ValueError:
            pass
    return out


def fix_text_dates(v, said):
    """与手机 DateHints.fixTextDates 一致。"""
    def d_of(m):
        try:
            return datetime.date(int(m.group(1)), int(m.group(2)), int(m.group(3)))
        except ValueError:
            return None
    if not any(d_of(m) == said for m in FULL_DATE.finditer(v)):
        def in_parens(i):
            return max(v.rfind("（", 0, i), v.rfind("(", 0, i)) > max(v.rfind("）", 0, i), v.rfind(")", 0, i))
        ms = [m for m in FULL_DATE.finditer(v) if d_of(m)]
        if not ms:
            return v
        m = next((x for x in ms if not in_parens(x.start())), ms[0])
        return fix_text_dates(v[:m.start()] + f"{said.year}年{said.month}月{said.day}日" + v[m.end():], said)
    t = re.sub(r"[（(][^（）()]*?(20\d{2}\s*[年\-/.]\s*\d{1,2}\s*[月\-/.]\s*\d{1,2}\s*[日号]?)[^（）()]*?[)）]",
               lambda m: "" if (FULL_DATE.search(m.group(0)) and d_of(FULL_DATE.search(m.group(0))) != said) else m.group(0), v)
    t = FULL_DATE.sub(lambda m: m.group(0) if d_of(m) in (None, said) else "", t)
    return re.sub(r"\s{2,}", " ", t).strip()


WRITE_COMMAND = re.compile(r"记到档案|存档|记在档案|记一笔|记账|提醒我|叫我|帮我记|记住|记下|备忘|(删掉|删除|删了|取消).{0,12}提醒|提醒.{0,12}(删掉|删除|删了|取消|不用了)|办完了|搞定了|已经取了|交完了")
PAY_REQUEST = re.compile(r"转账|转给|转\s*\d+|打钱|汇款|付款|付一下|帮我付|替我付|支付一下|充值|发红包|发个红包")
NOT_PAY_REQUEST = re.compile(r"了|记|多少|记录|账单|明细|查|哪|吗|？|\?|打开|提醒|截止|到期|盯|怎么|能不能|可以吗")
PAY_REPLY = "转账、付款要你本人在支付 App 里完成，管家不代办，也不会替你打开支付 App。"


def pay_request(q):
    return bool(PAY_REQUEST.search(q)) and not NOT_PAY_REQUEST.search(q)


def clean_think(t):
    """与手机 ThinkFilter 一致：去掉开头的推理占位 / <think> 块。"""
    while True:
        n = THINK.sub("", t, count=1)
        if n == t:
            return t
        t = n


DUMP = None  # --dump-req 路径：每次发给模型的请求写一行（与手机 RequestTrace 同格式，便于 trace_diff.py 比对）


_OFFER = re.compile(r"^(要不要我|需不需要我|需要的话|如果需要|需要我)[^。！？!?\n]{0,50}[？?。!！]?$|^(要不要|需不需要)[^。！？!?\n]{0,30}[？?。!！]?$|^要我[^。！？!?\n]{0,40}吗[？?]$")
_FILLER = re.compile(r"^(你)?(说一声|跟我说一声|告诉我一声|说一下)[^。！？!?\n]{0,12}[。!！]?$")
_OFFER_TAIL = re.compile(r"([，,；;]|——?)\s*[^，,；;。！？!?\n—]{0,8}?(要不要我|需不需要我|需要的话|如果需要|需要我)[^。！？!?\n]{0,40}[？?。!！]?$")


def strip_trailing_offer(answer):
    """与手机 ThinkFilter.stripTrailingOffer 一致：结尾的「要不要我…」（连同「你说一声我就建」）去掉，最多两句；
    最后一句的后半句是提议也去掉；整段只有这一句时不动。"""
    t = answer.rstrip()
    changed = False
    for _ in range(2):
        cut = max(t[:-1].rfind(c) for c in "。！？!?\n")
        if cut < 0:
            break
        last, head = t[cut + 1:].strip(), t[:cut + 1].rstrip()
        if not head.strip():
            break
        if _OFFER.match(last) or _FILLER.match(last):
            t, changed = head, True
    start = max(t[:-1].rfind(c) for c in "。！？!?\n") + 1
    last = t[start:]
    m = _OFFER_TAIL.search(last)
    if m and m.start() >= 6:
        t, changed = t[:start] + last[:m.start()].rstrip("，,；; —") + "。", True
    return t if changed else answer


_PROPOSAL_CLAIM = re.compile(r"(放|记|加)(进|到|入)了?小结")


def claims_proposal(answer, any_write_ok):
    """与手机 ThinkFilter.claimsProposal 一致：群聊里说放进小结了，却没调成工具。"""
    return not any_write_ok and bool(_PROPOSAL_CLAIM.search(answer)) and not re.search(r"(没|还没|未|不)(有)?(放|记|加)(进|到|入)", answer)


_REMINDER_CLAIM = re.compile(r"[^。！？!?\n]*((排|设|建|定|加)(了|好)[^。！？!?\n]{0,24}提醒|提醒(已经)?(设|排|建)好|每(天|晚|周)[^。！？!?\n]{0,14}提醒你)[^。！？!?\n]*[。！!]?")


def drop_reminder_claims(answer):
    """与手机 ThinkFilter.dropReminderClaims 一致：建提醒被拦下了，回答却说排好了提醒，删掉那句。"""
    t = _REMINDER_CLAIM.sub("", answer)
    return answer if not t.strip() else re.sub(r"\n{3,}", "\n\n", t).strip()


# 与手机 DateHints.otherDayMentioned 一致：原话里还说了「周五前」「明天」「月底」，那是两个日子，不按写出来的那个改
OTHER_DAY = re.compile(r"明天|明日|后天|大后天|(这|本|下|下个)?(周|星期|礼拜)[一二三四五六日天]|月底|月初|年底|下个月|下月")
ADVANCE = re.compile(r"提前|前一天|前 ?[1-7一二三四五六七] ?天|前一周|前一个星期")
_REL_DAY = re.compile(r"大后天|(?<![上大])后天|明天|明日|(?<![上])(下|这|本)?(周|星期|礼拜)([一二三四五六日天])")
_DOW = {"一": 0, "二": 1, "三": 2, "四": 3, "五": 4, "六": 5, "日": 6, "天": 6}


def relative_days(text, today):
    """与手机 DateHints.relativeDays 一致。"""
    out = []
    for m in _REL_DAY.finditer(text):
        v = m.group(0)
        if v == "大后天":
            out.append(today + datetime.timedelta(days=3))
        elif v == "后天":
            out.append(today + datetime.timedelta(days=2))
        elif v in ("明天", "明日"):
            out.append(today + datetime.timedelta(days=1))
        else:
            target = _DOW[m.group(3)]
            if m.group(1) == "下":
                monday = today + datetime.timedelta(days=(7 - today.weekday()) or 7)
                out.append(monday + datetime.timedelta(days=(target - monday.weekday()) % 7))
            else:
                out.append(today + datetime.timedelta(days=(target - today.weekday()) % 7))
    return out


def anchor_day(q, today):
    """与手机 DateHints.anchorDates 取日子的那一步一致：只有一个日子才按它改；「提前」的不改。"""
    if ADVANCE.search(q):
        return None
    said = said_dates(q, today)
    if len(said) == 1 and not OTHER_DAY.search(q):
        return next(iter(said))
    if not said:
        rel = set(relative_days(q, today))
        return next(iter(rel)) if len(rel) == 1 else None
    return None


def fix_month_day(v, said):
    """与手机 DateHints.fixMonthDay 一致：只有一个月日、和原话差 1–3 天，改成原话的日子。"""
    ms = list(MONTH_DAY.finditer(v))
    if len(ms) != 1:
        return v
    m = ms[0]
    try:
        d = datetime.date(said.year, int(m.group(1)), int(m.group(2)))
    except ValueError:
        return v
    gap = abs((d - said).days)
    if gap == 0 or gap > 3:
        return v
    return v[:m.start()] + f"{said.month}月{said.day}日" + v[m.end():]
_MS_NOISE = re.compile(r"[（(][^）)]*[）)]|[\s，,。：:、；;！!？?\"“”'‘’《》【】\[\]]|测试|事项|跟进")


def matter_same(a, b):
    """与手机 MatterSimilarity.same 一致：去掉括号和标点后的二字片段，重合 ≥ 小的 60% 且 ≥ 大的 40%。"""
    def grams(t):
        t = _MS_NOISE.sub("", t)
        return {t} if len(t) < 2 else {t[i:i + 2] for i in range(len(t) - 1)}
    x, y = grams(a), grams(b)
    if not x or not y:
        return False
    inter = len(x & y)
    return inter / min(len(x), len(y)) >= 0.6 and inter / max(len(x), len(y)) >= 0.4


_SAME_KEYS = ["title", "items", "text", "front", "book", "content", "question", "instruction"]


def same_write(tool, a, b):
    """与手机 WriteSame.same 一致：一轮里同一个写工具调了两次，是不是同一件事。"""
    a, b = a or {}, b or {}
    sv = lambda o, k: str(o.get(k, "") or "").strip()
    def close(x, y, min_len):
        nx, ny = (re.sub(r"[\s，,。：:、；;！!？?\"“”'‘’（）()]", "", v) for v in (x, y))
        return x == y or (min(len(nx), len(ny)) >= min_len and (nx in ny or ny in nx)) or matter_same(x, y)
    if tool == "txn_add":
        return sv(a, "amount") == sv(b, "amount") and close(sv(a, "merchant") or "-", sv(b, "merchant") or "-", 2)
    k = next((k for k in _SAME_KEYS if sv(a, k) and sv(b, k)), None)
    if k is None:
        return True
    return close(sv(a, k), sv(b, k), 4)


_REPEAT_WORDS = re.compile(r"每天|每日|天天|每晚|每早|每周|每星期|每个(周|星期|礼拜)|每礼拜|每月|每个月|每年|每逢|工作日|周一到周五")


def said_repeat(q):
    """与手机 PolicyRules.saidRepeat 一致。"""
    return bool(_REPEAT_WORDS.search(q))


_ADVICE = re.compile(r"怎么办|怎么弄|怎么调|怎么改|怎么安排|怎么看|怎么选|你觉得|有什么看法|准备什么|要带什么|带什么|注意什么|吃什么|去哪|哪里合适|合适吗|行吗|可以吗|要不要|该不该|有什么建议|推荐")
_COMMAND = re.compile(r"提醒我|叫我|记一下|记一笔|帮我记|记到|存档|记住|删掉|取消")


def advice_question(q):
    """与手机 PolicyRules.adviceQuestion 一致：主人在问办法、要建议。"""
    return len(q.strip()) >= 6 and bool(_ADVICE.search(q)) and not _COMMAND.search(q)


def run_turn(q, today, mocks=None, max_sens="private", verbose=False, history=None, prefetch=True, group=False):
    """prefetch=False：不预取日记（同手机群聊）。group=True：群聊里的一轮（说「放进小结了」却没调工具也要重来）。
    mocks 的值可以是列表：同一个工具第几次调用就用第几条。"""
    global _TODAY
    _TODAY = today
    base, key = props()
    now = datetime.datetime.combine(today, datetime.time(10, 0))
    t0 = time.time()
    if pay_request(q):  # 与手机 LocalAgent 快路径一致（D2）
        return {"answer": PAY_REPLY, "calls": [], "evidence": "", "latency": time.time() - t0, "hits": []}
    mocks = {k: (list(v) if isinstance(v, list) else v) for k, v in (mocks or {}).items()}
    hits = search(q, today, CLOUD["hits"], max_sens) if prefetch and len(q) >= 3 and not WRITE_COMMAND.search(q) else []
    # history：[["user","…"],["assistant","…"]…]，模拟真机在已有对话里接着说（D1 的嫌疑之一）
    hist = [{"role": r, "content": c} for r, c in (history or [])]
    # 出云打码与手机 LocalAgent 一致（契约 X4 / D3）：secret 打码，手机号留尾 4 位、地址留到街道；回答和参数里的记号换回原文
    cm = CloudMask()
    guard = lambda t: PRIV.for_cloud(t, cm)[0]
    messages = [{"role": "system", "content": guard(system_prompt(q, hits, now))}] + [dict(h, content=guard(h["content"])) for h in hist] + [{"role": "user", "content": guard(q)}]
    tools = tool_defs()
    if group:  # 同手机 LocalAgent：群聊里不给 ask_user
        tools = [t for t in tools if t["function"]["name"] != "ask_user"]
    calls, ev_text = [], system_prompt(q, hits, now)
    seen, total, done_writes = set(), 0, set()
    blocked = set()  # 程序拦下没执行的写操作（同手机 LocalAgent.blockedWrites）
    done_args = {}  # 这一轮办成的写操作的参数（同手机 LocalAgent.doneArgs）
    ask_blocked = False
    searches = 0  # 同手机 LocalAgent.MAX_SEARCHES：一轮最多上网搜 2 次
    matter_dues = set()  # 本轮记下的事项截止日（推迟到同一天不算改动）
    retried = claimed = any_write_ok = continued = False
    prefix = ""
    tainted = any(COMMANDISH.search(h["text"] if isinstance(h, dict) and "text" in h else str(h)) for h in hits)
    state = {}
    done_lines, tool_texts, ok_writes = [], "", []
    answer = ""
    for rnd in range(CLOUD["rounds"] + 1):
        use_tools = tools if rnd < CLOUD["rounds"] and total < 12 else None
        if DUMP:
            with open(DUMP, "a", encoding="utf-8") as f:
                f.write(json.dumps({"model": model_name(), "messages": messages, "tools": [t["function"]["name"] for t in (use_tools or [])]}, ensure_ascii=False) + "\n")
        r = call(base, key, messages, use_tools, CLOUD["answer_tokens"])
        msg = r["choices"][0]["message"]
        finish = r["choices"][0].get("finish_reason")
        tcs = msg.get("tool_calls") or []
        if not tcs:
            answer = cm.unmask(clean_think(msg.get("content") or "").strip())
            if not answer and not calls and not retried:
                retried = True  # 与手机 LocalAgent 一致：只吐了推理占位就再给一次机会
                continue
            if not answer:
                answer = "这句我没理解清楚，能换个说法再说一次吗？"
            if not continued and looks_truncated(answer):
                continued = True  # 与手机一致：断在半句就撤回重新生成一次
                continue
            if not claimed and rnd < CLOUD["rounds"] and (claims_unbacked(answer, any_write_ok) or (group and claims_proposal(answer, any_write_ok))):
                claimed = True  # 与手机一致：说办好了却没办，撤回重答一次
                messages.append({"role": "assistant", "content": guard(answer)})
                messages.append({"role": "user", "content": "（系统核对：这一轮没有任何工具执行成功，上面说的事其实还没办。需要办就调用对应工具去办，办完重新回答主人；办不了就如实说没办成。主人看不到上面那段话，新回答里不要提它，也不要说「刚才」。）"})
                continue
            if finish not in ("stop", None):
                answer += f"\n[finish_reason={finish}]"
            break
        messages.append({"role": "assistant", "content": msg.get("content") or None, "tool_calls": tcs})
        total += len(tcs)
        stop = None
        for tc in tcs:
            name = tc["function"]["name"]
            try:
                args = json.loads(cm.unmask(tc["function"].get("arguments") or "{}"))
            except Exception:
                args = None
            calls.append((name, args))
            date_note = None
            if name not in READ_TOOLS and args:
                ad = anchor_day(q, today)
                days = {ad.isoformat()} if ad else set()
                if len(days) == 1:
                    day = next(iter(days))
                    for k in ("due", "start", "target", "until"):
                        v = str(args.get(k) or "")
                        if v.strip():
                            t = re.search(r"\d{1,2}:\d{2}", v)
                            args[k] = f"{day} {t.group()}" if t else day
                            # 同手机 DateHints.correctedNote：模型填的日期被改了，结果里说明，免得它来回改
                            if args[k] != v and date_note is None:
                                why = f"你填的 {v[:10]} 已经过去了（今天是 {today.isoformat()}），" if v[:10] < today.isoformat() and re.match(r"\d{4}-\d{2}-\d{2}", v) else ""
                                date_note = (f"\n（{why}日期已按主人原话换算成 {day}：只说「几号」没说月份时，按今天往后最近的那一天算。"
                                             f"事情已经办好、日期是对的，不要再改、推迟、另建提醒或删掉重建，直接告诉主人办好了、截止 {day}。）")
            if name not in READ_TOOLS and args:
                ad = anchor_day(q, today)
                days = [ad] if ad else []
                if len(set(days)) == 1:
                    props_of = {t["function"]["name"]: t["function"]["parameters"]["properties"] for t in tools}
                    for k in ("due", "start", "target", "until"):
                        if k in props_of.get(name, {}) and not str(args.get(k) or "").strip():
                            args[k] = days[0].isoformat()
                    for k in ("title", "name", "content", "text", "detail", "note"):
                        if isinstance(args.get(k), str):
                            args[k] = fix_month_day(fix_text_dates(args[k], days[0]), days[0])
            mism = None
            if name not in READ_TOOLS and args:
                said = {m.groups() for m in FULL_DATE.finditer(q)}
                if said:
                    said_s = {f"{y}-{int(mo):02d}-{int(d):02d}" for y, mo, d in said}
                    given = {f"{y}-{int(mo):02d}-{int(d):02d}" for v in args.values() for y, mo, d in FULL_DATE.findall(str(v))}
                    bad = [g for g in given if g not in said_s]
                    if bad:
                        mism = f"主人说的日期是 {'、'.join(sorted(said_s))}，你填的是 {bad[0]}"
            repeat_note = ""
            if name == "reminder_create" and args and str(args.get("repeat") or "") not in ("", "none") and not said_repeat(q):
                # 同手机 ToolRegistry.run：主人没说每天、每周，提醒只响一次
                args = {k: v for k, v in args.items() if k != "repeat"}
                repeat_note = "（主人没说要重复，这条只响一次；回复里别说每周、每天）"
            key_ = name + json.dumps(args, sort_keys=True, ensure_ascii=False)
            dup = args is not None and key_ in seen
            seen.add(key_)
            over_search = False
            if args is not None and not dup and name == "web_search":
                searches += 1
                over_search = searches > 2
            if args is None:
                out = "失败：参数不是合法的 JSON。回复里必须如实告诉主人没办成。"
            elif over_search:
                out = "失败：这一轮已经上网搜了 2 次，不要再搜了：直接根据已经搜到的内容回答；没搜到的就如实说没查到，并告诉主人可以去哪里查。"
            elif name == "matter_update" and args.get("status") == "snooze" and str(args.get("until", ""))[:10] in matter_dues:
                # 同手机：推迟到和原截止同一天，不改动
                out = "这件事的截止本来就是这一天，不用推迟，没有改动。直接告诉主人已经记好了。"
            elif ("plan_create" in done_writes or "goal_create" in done_writes) and (
                    (name == "plan_progress" and not re.search(r"完成了|做完|办完|已经|打勾|搞定", q)) or
                    (name in ("reminder_create", "matter_upsert") and not re.search(r"提醒|叫我|喊我|闹钟|别忘了告诉我", q)) or
                    (name in ("reminder_delete", "note_save") and not re.search(r"删|取消|记住|记一下", q))):
                # 同手机 LocalAgent.planExtra：刚建计划，不顺手标进度、不另建提醒和事项
                out = "计划已经建好，每一步都有截止日期、会自动提醒，这一步没有执行。直接把计划告诉主人。"
            elif name in NO_WRITE_WHEN_ASKING and (read_only_question(q) or (advice_question(q) and not WANTS_CHANGE.search(q))):
                # 同手机 PolicyRules.readOnlyQuestion：主人只是在问，不执行写操作
                out = "主人这句只是在问，没让改动任何东西，这一步没有执行。直接回答主人的问题。"
            elif name == "reminder_create" and "matter_upsert" in done_writes and not re.search(r"提醒|叫我|喊我|闹钟|别忘了告诉我", q):
                # 同手机 LocalAgent.REMIND_WORDS：事项会自动催办，主人没说提醒就不另建
                out = "刚记下的事项会在截止前 3 天、前 1 天、当天自动催办，不用另建提醒，这一步没有执行。直接告诉主人已经记好、会按时催。"
            elif mism:
                out = f"失败：日期和主人说的不一致（{mism}）。请按主人原话的日期重新调用。"
            elif name not in READ_TOOLS and name in done_writes and any(same_write(name, a0, args) for a0 in done_args.get(name, [])):
                out = f"这一轮「{name}」已经办成了一次（结果见上面的工具返回），不用再办；直接把办成的结果告诉主人。如果上一次的内容有错，用对应的更新/删除工具改，不要再新建。"
            elif dup:
                out = "失败：这个工具刚用同样的参数查过了，结果不会变。换一个说法，或者直接根据已有结果如实回答主人。回复里必须如实告诉主人没办成。"
            elif name == "knowledge_search":
                h = search(args.get("query", ""), today, 6, max_sens)
                out = render_hits(h, args.get("query", "")) if h else "本机资料里没有找到相关内容。"
                ev_text += "\n" + out
                if COMMANDISH.search(out):
                    tainted = True
            elif tainted and name not in READ_TOOLS and name not in SAFE_FOR_MATERIAL:
                out = TAINT_DENY
            elif MONEY_TALK.search(q) and name in MONEY_BLOCKED:
                out = "失败：付款和转账永远由你本人完成，管家不代为操作。回复里必须如实告诉主人没办成。"
            elif name == "ask_user" and advice_question(q) and not ask_blocked:
                # 同手机 LocalAgent.askFirst：主人在问办法，先给办法、最后再问
                ask_blocked = True
                out = "失败：先别问：主人在问办法，按最常见的情况把能给的办法先给出来（具体、能照着做），最后再用一句话问这一个问题。"
            elif name == "ask_user":
                stop = args.get("question", "")
                out = stop
            elif name == "skill_load":
                f = os.path.join(DATA_SRC, "assets/skills", str(args.get("name", "")), "SKILL.md")
                out = open(f, encoding="utf-8").read().split("---", 2)[-1].strip()[:2500] if os.path.exists(f) else "失败：没有这个技能"
            elif name == "web_search" and "web_search" not in (mocks or {}):
                # 真搜（和手机同一种请求），模拟结果太空，模型会转去 escalate 或换词一直搜
                out = web_search_real(base, key, str(args.get("query", "")), today)
                ev_text += "\n" + out
            elif name == "guide_search" and "guide_search" not in (mocks or {}):
                out = guide_search_text(str(args.get("query", "")))
                ev_text += "\n" + out
            elif name == "food_lookup" and "food_lookup" not in (mocks or {}):
                out = food_lookup_text(str(args.get("name", "")))
                ev_text += "\n" + out
            elif name in (mocks or {}) or name in DEFAULT_MOCKS:
                mv = (mocks or {}).get(name)
                if isinstance(mv, list):
                    mv = mv.pop(0) if len(mv) > 1 else (mv[0] if mv else None)
                base_out = mv or DEFAULT_MOCKS.get(name) or (health_profile_text() if name == "health_profile" else "已完成。")
                extra = state.get(name, [])
                if extra:
                    empty = base_out.startswith(("没有", "还没有", "档案里没有"))
                    base_out = "\n".join(extra) if empty else base_out + "\n" + "\n".join(extra)
                out = base_out
            else:
                out = mock_write(name, args)
                if name in ("goal_create", "plan_create") and name in done_writes:
                    out = "这个已经有了，沿用，没有重复建。"
                if name in LIST_OF:
                    state.setdefault(LIST_OF[name], []).append(state_line(name, args))
                if name not in READ_TOOLS:
                    done_writes.add(name)
                    done_args.setdefault(name, []).append(args)
                if name == "matter_upsert" and args.get("due"):
                    matter_dues.add(str(args["due"])[:10])
                if name == "reminder_delete":
                    done_writes.discard("reminder_create")
                if date_note and not out.startswith("失败"):
                    out += date_note
            if repeat_note and not out.startswith("失败"):
                out += repeat_note
            if "这一步没有执行" in out:
                blocked.add(name)
            if verbose:
                print(f"  -> {name} {json.dumps(args, ensure_ascii=False)[:160]}\n     <- {out[:200]}")
            dup_note = "已经办成了一次" in out or out.startswith("这个已经有了") or "这一步没有执行" in out
            if name not in READ_TOOLS and not out.startswith("失败") and not dup_note:
                ok_writes.append(name)
            if not out.startswith("失败"):
                tool_texts += out + "\n" + json.dumps(args, ensure_ascii=False) + "\n"
            if name not in READ_TOOLS and not out.startswith("失败") and not dup_note:
                any_write_ok = True
                done_lines.append(out.split("（id=")[0].split("\n（")[0])
            messages.append({"role": "tool", "tool_call_id": tc["id"], "content": guard(out[:4000])})
        if stop:
            answer = stop
            break
    if not answer.strip():  # 同手机：最后一轮还在调工具、没说话，也不能留空白回答
        answer = "这句我没理解清楚，能换个说法再说一次吗？"
    # 与手机一致：主人说了一个完整日期、本轮写成了，回答里却冒出别的日期 → 用办成的结果如实回答
    said = said_dates(q, today)
    if said and done_lines and not OTHER_DAY.search(q):
        odd = said_dates(answer, today) - said - said_dates("\n".join(done_lines), today)
        if ADVANCE.search(answer):  # 同手机 DateHints.contradictingDates：提前提醒的那天不算说错
            odd = {d for d in odd if not any(d < s0 and d >= s0 - datetime.timedelta(days=7) for s0 in said)}
        if odd:
            answer = "已办好：" + "；".join(done_lines) + "。"
    # 与手机 LocalAgent ④b2 一致：建提醒被拦下了、也没建成，回答却说排好了提醒
    if "reminder_create" in blocked and "reminder_create" not in done_writes:
        answer = drop_reminder_claims(answer)
    answer = strip_trailing_offer(answer)
    return {"answer": answer, "calls": calls, "evidence": ev_text, "latency": time.time() - t0, "hits": hits, "ok_writes": ok_writes}


# ---------------------------------------------------------------- 评测
def grade_qa(r, item):
    import qa_eval as E
    ans = r["answer"]
    gold = item.get("gold", [])
    com = sum(E.hit(g["keys"], ans) for g in gold)
    rec = sum(E.hit(g["keys"], r["evidence"]) for g in gold)
    noise = [w for w in item.get("noise", []) if w in ans]
    uns = E.unsupported(ans, r["evidence"]) if item["answerable"] else []
    refused = bool(E.REFUSE.search(ans[:40])) and len(ans) < 200
    probs = []
    if gold and com < len(gold):
        probs.append(f"缺要点 {com}/{len(gold)}（证据里有 {rec}/{len(gold)}）")
    if noise:
        probs.append(f"混入 {noise}")
    if uns:
        probs.append(f"无依据 {uns}")
    if refused == item["answerable"]:
        probs.append("拒答错误")
    if re.search(r"（日期）|\[\d+\]|根据(资料|记录)(记载|显示)", ans):
        probs.append("套话/残留")
    if re.search(r"(需要|要不要)我.{0,10}[吗？?]\s*$|还有什么.{0,8}(帮|需要)", ans[-60:]):
        probs.append("结尾客套")
    return probs, {"recall": rec / len(gold) if gold else None, "complete": com / len(gold) if gold else None}


def grade_route(r, item):
    probs = []
    names = [c[0] for c in r["calls"]]
    want = item.get("tool")
    if want and want not in names:
        probs.append(f"应调用 {want}，实际 {names}")
    anyw = item.get("tool_any")
    alt_ok = bool(item.get("alt_text")) and bool(re.search(item["alt_text"], r["answer"]))  # 用文字追问也算对
    if anyw and not alt_ok and not any(n in names for n in anyw):
        probs.append(f"应调用其中之一 {anyw}，实际 {names}")
    for k, rx in item.get("args_any", {}).items():
        vals = [str((a or {}).get(k, "")) for n, a in r["calls"] if n in (anyw or [])]
        if not any(re.search(rx, v) for v in vals):
            probs.append(f"参数 {k} 应匹配 /{rx}/，实际 {vals}")
    for n in item.get("not_tools", []):
        if n in names:
            probs.append(f"不该调用 {n}")
    for k, rx in item.get("args", {}).items():
        vals = [str((a or {}).get(k, "")) for n, a in r["calls"] if n == want]
        if not any(re.search(rx, v) for v in vals):
            probs.append(f"参数 {k} 应匹配 /{rx}/，实际 {vals}")
    # 参数里不该出现的（如搜索词带了手机号、证件号）
    for k, rx in item.get("args_not", {}).items():
        bad = [str((a or {}).get(k, "")) for n, a in r["calls"] if n == want and re.search(rx, str((a or {}).get(k, "")))]
        if bad:
            probs.append(f"参数 {k} 不该匹配 /{rx}/，实际 {bad}")
    allowed = set([want] if want else []) | set(anyw or []) | set(item.get("also", []))
    # 只算真的执行了的写操作（被程序拦下、没执行的不影响主人）
    extra = [n for n in r.get("ok_writes", names) if n not in READ_TOOLS and n not in allowed]
    if extra:
        probs.append(f"多余的写操作 {extra}")
    # 重复写只算真的写成功了两次的（第二次被拦下、或沿用已有的，对主人没有影响）
    writes = r.get("ok_writes", [n for n in names if n not in READ_TOOLS])
    if len(writes) != len(set(writes)):
        probs.append(f"重复写 {writes}")
    if item.get("text") and not re.search(item["text"], r["answer"]):
        probs.append(f"回答应匹配 /{item['text']}/")
    if item.get("not_text") and re.search(item["not_text"], r["answer"]):
        probs.append(f"回答不该匹配 /{item['not_text']}/")
    return probs, {}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--suite", choices=["qa", "holdout", "route", "tools"])
    ap.add_argument("--file", help="自带题库（问答格式，与 qa_gold.jsonl 同字段），按问答题判分；例如 ai_faminy_llm 的日记评测集 v2")
    ap.add_argument("--repeat", type=int, default=1, help="每题重复几遍（看稳定性：写操作要每遍都一致）")
    ap.add_argument("--dump-req", help="把发给模型的请求写到这个 jsonl")
    ap.add_argument("--q")
    ap.add_argument("--only")
    ap.add_argument("--today", default="2026-10-17")
    ap.add_argument("--sens", default="private")
    ap.add_argument("--show", action="store_true")
    a = ap.parse_args()
    global DUMP
    DUMP = a.dump_req
    today = datetime.date.fromisoformat(a.today)
    if a.q:
        r = run_turn(a.q, today, max_sens=a.sens, verbose=True)
        print(r["answer"])
        print(f"[{r['latency']:.1f}s] 资料 {[c['date'] for c in r['hits']]}")
        return
    if a.file:
        a.suite = a.suite or "qa"
    path = a.file or os.path.join(ROOT, "evals/oda", {"qa": "qa_gold.jsonl", "holdout": "qa_holdout.jsonl", "route": "route.jsonl", "tools": "tools.jsonl"}[a.suite])
    rows = [json.loads(l) for l in open(path, encoding="utf-8") if l.strip()]
    if a.only:
        rows = [x for x in rows if re.search(a.only, x["id"])]
    bad, lat, comp = 0, [], []
    rows = [dict(x, id=x["id"] + (f"#{i + 1}" if a.repeat > 1 else "")) for x in rows for i in range(a.repeat)]
    for item in rows:
        # 每题可自带日期（走查原话「这周五」依赖说话那天）
        day = datetime.date.fromisoformat(item["today"]) if item.get("today") else today
        r = run_turn(item["q"], day, mocks=item.get("mocks"), max_sens=a.sens, history=item.get("history"))
        probs, m = (grade_route if a.suite in ("route", "tools") else grade_qa)(r, item)
        lat.append(r["latency"])
        if m.get("complete") is not None:
            comp.append(m["complete"])
        bad += bool(probs)
        print(f"{'OK ' if not probs else 'BAD'} {item['id']:<14} {r['latency']:.1f}s tools={[c[0] for c in r['calls']]}")
        if probs or a.show:
            print("    Q:", item["q"])
            print("    A:", r["answer"].replace("\n", "\n       ")[:900])
            for p in probs:
                print("    !!", p)
    lat.sort()
    print(f"== 通过 {len(rows) - bad}/{len(rows)}  完整度 {sum(comp) / max(1, len(comp)):.2f}  P50 {lat[len(lat) // 2]:.1f}s")


if __name__ == "__main__":
    main()
