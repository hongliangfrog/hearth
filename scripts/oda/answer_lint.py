#!/usr/bin/env python3
"""管家回答的输出质检（2026-10-31）：用规则找「说人话」层面的毛病，不判断事实对错（那是 run_eval / replay 的事）。

输入（任选，可多个）：
  run_eval.py 的 out.jsonl（每行有 id / answer）、replay 日志（「A: 」开头的行）、
  界面文字（ui_text 文件：每行一段界面上的文字，--ui）。
用法：
  answer_lint.py evals/oda/results/lint/out.jsonl [--ui today.txt] [--show]
输出：每类问题的次数和例子；有问题退出码 1。规则改了要同步 LintRules（若有），并加例子到本文件底部的自测。
"""
import argparse, json, re, sys

# (规则名, 说明, 判定函数(answer) -> 命中的片段或 None)
def _rx(p, flags=0):
    r = re.compile(p, flags)
    return lambda t: (m.group(0) if (m := r.search(t)) else None)


RULES = [
    ("empty_bullet", "空的列表项", _rx(r"(?m)^\s*[•·\-\*]\s*$")),
    ("dangling_heading", "悬空的小标题（冒号结尾，下面没内容）", _rx(r"(?m)^[^\n]{1,14}[：:]\s*\Z")),
    ("double_colon", "连着两个冒号", _rx(r"[：:]\s*[：:]")),
    ("double_prefix", "前缀叠了两层（已办好：事项：）", _rx(r"(已办好|已记下|办好了)[：:]\s*(事项|提醒|档案|记账|推迟|放下|办完)[：:]")),
    ("raw_tag", "内部标签 / 编号露出（[证件]、id=、mat_）", _rx(r"(?m)^\s*[a-z]+_[a-z_]+\s*$|\[(证件|保单|车辆|证照|健康|家人|学校|居家|other|doc|id)\]|id=|\b(mat|rem|txn|pend)_[0-9a-z]{4,}|\b[a-z]+_(create|upsert|update|list|search|delete)\b")),
    ("machine_time", "机器格式的时间（2026-10-30 08:00）", _rx(r"20\d\d-\d\d-\d\d \d\d:\d\d")),
    ("cut_date", "日期断在半截", _rx(r"20\d\d年\d{1,2}月\d?$|20\d\d-\d\d?-?$")),
    ("space_cjk", "中文之间多了空格", _rx(r"[）\u4e00-\u9fa5] (?=[\u4e00-\u9fa5])(?!周|星期)")),
    ("dup_line", "同一行出现两次", None),
    ("boilerplate", "每次都说的套话", _rx(r"到点会在这台手机上响铃通知|如有需要(请)?随时告诉我|希望对你有帮助")),
    ("tool_talk", "说出了系统内部的东西（工具、参数、调用）", _rx(r"调用.{0,6}工具|工具(返回|调用|结果)|参数|JSON|系统核对")),
    ("unused_citation", "挂了出处，但回答没用到这些资料", None),
    ("too_long", "太长（超过 450 字）", lambda t: (t[:20] + "…") if len(body_of(t)) > 450 else None),
]

SRC = re.compile(r"\n*—— 参考：(.+)$", re.S)


def body_of(t):
    return SRC.sub("", t).strip()


def check(answer):
    hits = []
    body = body_of(answer)
    for name, _, f in RULES:
        if f is None:
            continue
        x = f(body) if name != "too_long" else f(answer)
        if x:
            hits.append((name, x))
    lines = [l.strip() for l in body.splitlines() if len(l.strip()) >= 6]
    dup = [l for i, l in enumerate(lines) if l in lines[:i]]
    if dup:
        hits.append(("dup_line", dup[0][:40]))
    m = SRC.search(answer)
    if m:
        dates = re.findall(r"(?:20\d\d-)?(\d\d-\d\d)", m.group(1))
        cited = set(re.findall(r"20\d\d-(\d\d-\d\d)", body)) | {f"{int(a):02d}-{int(b):02d}" for a, b in re.findall(r"(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]", body)} | {f"{int(a):02d}-{int(b):02d}" for a, b in re.findall(r"(?<![\d-])(\d{1,2})-(\d{1,2})(?![\d-])", body)}
        if dates and not (set(dates) & cited):
            hits.append(("unused_citation", m.group(1)[:40]))
    return hits


def load(path):
    out = []
    with open(path, encoding="utf-8") as f:
        txt = f.read()
    if path.endswith(".jsonl"):
        for l in txt.splitlines():
            if l.strip().startswith("{"):
                o = json.loads(l)
                if o.get("answer"):
                    out.append((o.get("id", "?"), o["answer"]))
    else:  # replay 日志
        for i, m in enumerate(re.finditer(r"(?m)^\s*A: (.*)$", txt)):
            out.append((f"{path}#{i}", m.group(1).replace("\\n", "\n")))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="*")
    ap.add_argument("--ui", action="append", default=[], help="界面文字文件，每行一段")
    ap.add_argument("--show", action="store_true")
    a = ap.parse_args()
    items = []
    for p in a.files:
        items += load(p)
    for p in a.ui:
        with open(p, encoding="utf-8") as f:
            items += [(f"ui:{p}#{i}", l.rstrip("\n")) for i, l in enumerate(f) if l.strip()]
    by = {}
    bad_items = 0
    for id_, ans in items:
        h = check(ans)
        if h:
            bad_items += 1
        for name, x in h:
            by.setdefault(name, []).append((id_, x))
    desc = {n: d for n, d, _ in RULES}
    print(f"== 检查 {len(items)} 条，有问题 {bad_items} 条")
    for name, lst in sorted(by.items(), key=lambda kv: -len(kv[1])):
        print(f"{len(lst):3d}  {name}  {desc[name]}")
        for id_, x in lst[: (99 if a.show else 3)]:
            print(f"       {id_}: {x!r}"[:160])
    sys.exit(1 if by else 0)


# 自测：每条规则至少一个正例、一个反例
def _selftest():
    pos = {
        "empty_bullet": "要点：\n• \n明天晴",
        "double_colon": "具身智能：：完成 0/5 步",
        "double_prefix": "已办好：事项：还信用卡",
        "raw_tag": "已存入档案：[证件] 护照到期",
        "machine_time": "好的，2026-10-30 08:00 提醒你",
        "cut_date": "档案：测试护照到期：2027年5月2",
        "space_cjk": "（第一次 10-30） 提醒你",
        "boilerplate": "到点会在这台手机上响铃通知。",
    }
    neg = "好，明天早上 8 点提醒你给妈打电话。"
    for name, t in pos.items():
        assert any(n == name for n, _ in check(t)), (name, check(t))
    assert not check(neg), check(neg)
    assert any(n == "unused_citation" for n, _ in check("你想让我处理什么？\n\n—— 参考：日记 07-24"))
    assert not any(n == "unused_citation" for n, _ in check("你 10 月 7 日记了纳瓦尔的建议。\n\n—— 参考：日记 10-07"))


if __name__ == "__main__":
    _selftest()
    main()
