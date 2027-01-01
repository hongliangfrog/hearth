#!/usr/bin/env python3
"""群聊回放（电脑端，不要手机）：用和手机 GroupHost 一样的选择器提示、群聊规则和智能体定义，跑一轮群聊看谁说话、说了什么。

用法：group_replay.py [--file evals/agents/group.jsonl] [--only 正则] [--today 2026-11-01]
写操作不真的执行：返回「已作为提议放进小结」（和手机 proposeOnly 一致）。只是看提示词效果，判分以真机 EvalRunner 为准。
"""
import argparse, importlib.util, json, os, re, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
spec = importlib.util.spec_from_file_location("replay", os.path.join(HERE, "replay.py"))
R = importlib.util.module_from_spec(spec)
spec.loader.exec_module(R)

AGENTS = os.path.join(ROOT, "apps/android/core/data/src/main/assets/agents")
WRITE_TOOLS = ["meal_log", "profile_set", "reminder_create", "reminder_delete", "matter_upsert", "matter_update", "txn_add", "fact_upsert", "note_save",
               "goal_create", "plan_create", "plan_progress", "calendar_write", "shop_add", "shop_done", "reading_log", "card_add", "card_grade", "belief_note", "decision_memo"]
PROPOSED = "已放进小结，等主人确认后才执行（现在还没办）。"  # 与 ToolRegistry 的 PROPOSE 结果同一句


def agent(aid):
    t = open(os.path.join(AGENTS, aid, "AGENT.md"), encoding="utf-8").read()
    h = dict(re.findall(r"^([a-z_]+):\s*(.*)$", t.split("---")[1], re.M))
    kws = [x.strip() for x in h.get("keywords", "").strip("[] ").split(",") if x.strip()]
    return {"id": aid, "name": h["name"].strip(), "duty": h.get("duty", "").strip(), "keywords": kws}


def group_rules(title, members, me):
    # 与 Team.kt GroupCtx.prompt 同一段话（改了那边这里一起改）
    s = f"现在是在群聊「{title}」里，成员：主人、" + "、".join(m["name"] for m in members) + "。\n"
    s += "- 你只说你分管的事，最多 3 句（清单最多 5 条），像微信群里说话一样简短；不重复同事已经说过的，也不替同事回答。\n"
    s += "- 先直接回答或给出建议，再最多问一个问题；不要只问不答。\n"
    s += "- 要办的事（记事项、设提醒、记日程、记账、记饮食、加购物清单、改档案）你自己调用工具：系统会放进大总管的小结，主人点「确认」才执行。调了工具才说「放进小结了」，不要说「我会建」「麻烦某某记一下」。\n"
    s += "- 主人已经定下来的（时间、地点、要买什么），直接调用工具放进小结，不要再问要不要记。\n"
    s += "- 只有确实需要某位同事接着说时才写「@名字」，只能 @ 群里的成员；不要 @ 主人，不要把自己能办的事 @ 给同事。小结是系统自动出的，不用请大总管或别人放进小结。\n"
    s += "- 主人说了要办的才放进小结；主人只是在商量、问办法时，最多提一件最该记的（比如生日记进档案），别把建议都变成提醒、待办或机器人任务。\n"
    s += "- 群聊记录里【名字】开头的是同事说的话，「主人：」开头的是主人说的。"
    if me == "chief":
        s += "\n- 你是群里的主持：同事已经回答的不用重复，只补充没人管的部分。"
    return s


def selector(text, members, recent=""):
    # 与 GroupHost.pickSpeakers 同一段提示
    sys_p = "你在给一个家庭管家群聊挑发言人。成员：\n" + "\n".join(f"{m['id']}｜{m['name']}｜分管{m['duty']}" for m in members) + \
        "\n规则：挑和主人这句话直接相关的成员，最多 3 位，通常 1–2 位，按相关程度排、最相关的在前；" + \
        "主人问清单类的事（还有什么没办、这周有什么、花了多少）只挑一位；只是闲聊或应答（好的、收到、我先去忙了）就一个都不挑。" + \
        "只输出 JSON，如 {\"speakers\":[\"finance\"]}，speakers 里只能是上面的 id。"
    base, key = R.props()
    msgs = [{"role": "system", "content": sys_p}, {"role": "user", "content": (f"最近的群聊：\n{recent}\n\n" if recent else "") + "主人刚说：" + text}]
    r = R.call(base, key, msgs, None, 60)
    raw = r["choices"][0]["message"].get("content") or ""
    m = re.search(r"\{.*\}", raw, re.S)
    try:
        ids = [x for x in json.loads(m.group(0)).get("speakers", []) if x in [mm["id"] for mm in members]][:3] if m else None
    except Exception:
        ids = None
    return ids, raw


def mentions(text, members):
    out = []
    for m in members:
        names = [m["name"]] + ([m["name"][2:]] if len(m["name"]) >= 4 else [])
        if any("@" + n in text.replace("@ ", "@") for n in names):
            out.append(m["id"])
    return out


def asked_by(text, history, member_ids):
    """与 GroupRules.askedBy 一致：主人上一句之后，同事以问号结尾的话 → 由这几位接着说（只认 ≤24 字、不带问号的短答）。"""
    t = text.strip()
    if len(t) > 24 or "？" in t or "?" in t:
        return []
    tail = []
    for h in history:
        who, _, said = h.partition("：")
        tail = [] if who == "主人" else tail + [(who, said)]
    out = []
    for who, said in tail:
        if who in member_ids and said.rstrip().endswith(("？", "?")) and who not in out:
            out.append(who)
    return out[:3]


def cap3(t):
    parts = re.findall(r"[^。！？!?\n]+[。！？!?\n]?", t.strip())
    return "".join(parts[:3]).strip() if len(parts) > 3 else t.strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--file", default=os.path.join(ROOT, "evals/agents/group.jsonl"))
    ap.add_argument("--only")
    ap.add_argument("--today", default="2026-11-01")
    a = ap.parse_args()
    import datetime
    today = datetime.date.fromisoformat(a.today)
    rows = [json.loads(l) for l in open(a.file, encoding="utf-8") if l.strip()]
    if a.only:
        rows = [r for r in rows if re.search(a.only, r["id"])]
    orig_prompt = R.system_prompt
    for row in rows:
        members = [agent(x) for x in dict.fromkeys(["chief"] + row["members"])]
        text = row["input"]
        t0 = time.time()
        at = mentions(text, members)
        if at:
            speakers, why = at[:3], "@"
        elif re.match(r"^(好的?|好嘞|嗯+|ok|收到|谢谢|多谢|知道了|明白了?|行|可以|没问题|👍)[。！!~～.,，\s]*$", text.strip(), re.I):
            speakers, why = [], "应一声"
        elif asked_by(text, row.get("history", []), [m["id"] for m in members]):
            speakers, why = asked_by(text, row.get("history", []), [m["id"] for m in members]), "在回答同事的问题"
        else:
            speakers, why = selector(text, members, "\n".join(row.get("history", [])))
            speakers = speakers if speakers is not None else ["chief"]
        print(f"\n=== {row['id']}：{text}\n    发言：{speakers}（{why if isinstance(why, str) and len(why) < 60 else '选择器'}）")
        for sid in speakers:
            os.environ["AGENT_ID"] = sid
            rules = group_rules("评测群", members, sid)
            R.system_prompt = lambda q, hits, now, _r=rules: orig_prompt(q, hits, now) + "\n\n" + _r
            hist = []
            for h in row.get("history", []):
                who, t = h.split("：", 1)
                hist.append(["user", "主人：" + t] if who == "主人" else (["assistant", t] if who == sid else ["user", f"【{agent(who)['name']}】{t}"]))
            r = R.run_turn(text, today, mocks={t: PROPOSED for t in WRITE_TOOLS}, history=hist)
            calls = [c[0] for c in r["calls"]]
            name = agent(sid)["name"]
            ans = re.sub(rf"^(【{name}】|{name}[：:])+", "", r["answer"].strip())  # 与 GroupRules.cleanReply 一致
            print(f"    【{name}】{cap3(ans)}  tools={calls}")
        R.system_prompt = orig_prompt
        print(f"    用时 {time.time() - t0:.1f}s")


if __name__ == "__main__":
    main()
