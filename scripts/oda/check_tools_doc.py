#!/usr/bin/env python3
"""工具契约文档（V3 1.1）：从 ToolRegistry.kt / Rules.kt 源码生成 docs/shengji/ODA_TOOLS.md，并检查两边一致。

用法：
  check_tools_doc.py --write    重新生成文档（手写的「必测的坑」一栏会保留）
  check_tools_doc.py            只检查：文档里的工具名与 ToolRegistry 逐一对得上，否则退出码 1
"""
import argparse, os, re, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
BRAIN = os.path.join(ROOT, "apps/android/core/data/src/main/kotlin/com/hearth/core/data/brain")
DOC = os.path.join(ROOT, "docs/shengji/ODA_TOOLS.md")


def kstr(s):
    return s.replace('\\"', '"').replace("\\n", " ")


def specs():
    src = open(os.path.join(BRAIN, "ToolRegistry.kt"), encoding="utf-8").read()
    out = []
    starts = [m.start() for m in re.finditer(r'Spec\("([a-z_]+)"', src)]
    for i, st in enumerate(starts):
        body = src[st: starts[i + 1] if i + 1 < len(starts) else src.find(").associateBy", st)]
        name = re.match(r'Spec\("([a-z_]+)"', body).group(1)
        desc = kstr(re.match(r'Spec\("[a-z_]+",\s*"((?:[^"\\]|\\.)*)"', body).group(1))
        props = re.search(r'mapOf\((.*?)\),\s*(listOf\(|emptyList)', body, re.S)
        params = re.findall(r'"([a-zA-Z_]+)" to "((?:[^"\\]|\\.)*)"', props.group(1)) if props else []
        req = re.search(r'\),\s*listOf\(([^)]*)\)', body)
        required = re.findall(r'"([a-zA-Z_]+)"', req.group(1)) if req else []
        dones = [kstr(d) for d in re.findall(r'done = "((?:[^"\\]|\\.)*)"', body)]
        fails = [kstr(f) for f in re.findall(r'ToolOutcome\(false, "((?:[^"\\]|\\.)*)"', body)][:3]
        oks = [kstr(f) for f in re.findall(r'ToolOutcome\(true, "((?:[^"\\]|\\.)*)"', body)][:2]
        if not dones and not oks:
            # 委托给别处实现（base.createReminder、matters.add、planner.createPlan…）：去实现函数里找
            for fn in re.findall(r"\b(?:base|matters|planner|insights|skills|device\.get\(\)|tools)\.([a-zA-Z]+)\(", body):
                impl = impl_body(fn)
                if impl:
                    dones += [kstr(d) for d in re.findall(r'done = "((?:[^"\\]|\\.)*)"', impl)]
                    fails += [kstr(f) for f in re.findall(r'ToolOutcome\(false, "((?:[^"\\]|\\.)*)"', impl)][:3]
                    oks += [kstr(f) for f in re.findall(r'ToolOutcome\(true, "((?:[^"\\]|\\.)*)"', impl)][:2]
                    break
        out.append(dict(name=name, desc=desc, params=params, required=required, done=dones[:2], fails=fails[:3], oks=oks[:2]))
    return out


_impl_src = None


def impl_body(fn):
    """在 brain/ 与 knowledge/ 的源码里找 `fun fn(` 的函数体（到下一个 fun 为止）。"""
    global _impl_src
    if _impl_src is None:
        k = os.path.join(BRAIN, "..", "knowledge")
        _impl_src = "\n".join(open(os.path.join(d, f), encoding="utf-8").read() for d in (BRAIN, k) for f in os.listdir(d) if f.endswith(".kt"))
    m = re.search(rf"fun {fn}\(", _impl_src)
    if not m:
        return None
    nxt = re.search(r"\n    (?:suspend |private |internal )*fun ", _impl_src[m.end():])
    return _impl_src[m.start(): m.end() + (nxt.start() if nxt else 3000)]


def tiers():
    src = open(os.path.join(BRAIN, "Rules.kt"), encoding="utf-8").read()
    sets = {k: set(re.findall(r'"([a-z_]+)"', re.search(rf"private val {k} = (?:SAFE_FOR_MATERIAL \+ )?setOf\((.*?)\)", src, re.S).group(1)))
            for k in ("READ", "EXTERNAL", "SAFE_FOR_MATERIAL", "DESTRUCTIVE")}
    auto = sets["SAFE_FOR_MATERIAL"] | set(re.findall(r'"([a-z_]+)"', re.search(r"AUTONOMOUS_OK = SAFE_FOR_MATERIAL \+ setOf\((.*?)\)", src, re.S).group(1)))
    blocked = set(re.findall(r'"([a-z_]+)"', re.search(r"MONEY_BLOCKED = setOf\((.*?)\)", src, re.S).group(1)))

    def tier(n):
        if n in sets["READ"]:
            return "读"
        if n in sets["EXTERNAL"]:
            return "外部（先确认）"
        if n in sets["DESTRUCTIVE"]:
            return "可撤销写 · 删除类（非你亲口说的要确认）"
        return "可撤销写"

    def who(n):
        if n in sets["READ"]:
            return "任何来源"
        parts = ["你亲口说"]
        if n in auto:
            parts.append("管家后台")
        if n in sets["SAFE_FOR_MATERIAL"]:
            parts.append("资料里的内容（短信/屏幕）")
        return "、".join(parts)
    return tier, who, blocked


def pits(old):
    """保留文档里手写的「必测的坑」。"""
    out = {}
    for m in re.finditer(r"^### `([a-z_]+)`.*?^- 必测的坑：(.*?)$", old, re.S | re.M):
        out[m.group(1)] = m.group(2).strip()
    return out


def render(ss, tier, who, blocked, keep):
    lines = ["# 管家工具契约（V3 1.1）", "",
             "> 由 `scripts/oda/check_tools_doc.py --write` 从 `ToolRegistry.kt` 与 `Rules.kt` 生成；改了工具就重跑，"
             "`check_tools_doc.py` 会检查两边是否对得上。「必测的坑」一栏是手写的，重新生成时保留。", "",
             f"共 {len(ss)} 个工具。回放用例：`evals/oda/tools.jsonl`（`replay.py --suite tools --repeat 5`）。", ""]
    for s in ss:
        n = s["name"]
        lines.append(f"### `{n}`")
        lines.append(f"- 作用：{s['desc']}")
        lines.append(f"- 分级：{tier(n)}；谁能触发：{who(n)}" + ("；说到转账付款时禁用" if n in blocked else ""))
        ps = "；".join(f"`{k}`{'（必填）' if k in s['required'] else ''} {v}" for k, v in s["params"]) or "无"
        lines.append(f"- 参数：{ps}")
        lines.append(f"- 成功返回：{' / '.join(s['oks']) or '（查询结果正文）'}")
        lines.append(f"- 失败返回：{' / '.join(s['fails']) or '执行出错原文；回复里必须如实告诉主人没办成'}")
        lines.append(f"- 界面上那一行：{' / '.join(s['done']) or ('（读类工具不出结果行）' if tier(n) == '读' else '（无结果行，按回答文字）')}")
        lines.append(f"- 必测的坑：{keep.get(n, '待补')}")
        lines.append("")
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--write", action="store_true")
    ap.add_argument("--json", metavar="PATH", help="另外把手机工具清单写成 JSON（契约 X5：contracts/x5/phone-tools.json）")
    a = ap.parse_args()
    ss = specs()
    tier, who, blocked = tiers()
    if a.json:
        doc = {"version": 1, "source": "ai_app/apps/android/core/data/.../brain/ToolRegistry.kt",
               "tools": [{"name": s["name"], "description": s["desc"], "tier": tier(s["name"]),
                          "params": dict(s["params"]), "required": s["required"]} for s in ss]}
        import json
        with open(a.json, "w", encoding="utf-8") as f:
            json.dump(doc, f, ensure_ascii=False, indent=2)
            f.write("\n")
    old = open(DOC, encoding="utf-8").read() if os.path.exists(DOC) else ""
    if a.write:
        open(DOC, "w", encoding="utf-8").write(render(ss, tier, who, blocked, pits(old)))
        print(f"写入 {DOC}：{len(ss)} 个工具")
        return
    in_doc = set(re.findall(r"^### `([a-z_]+)`", old, re.M))
    in_src = {s["name"] for s in ss}
    if in_doc != in_src:
        print("不一致：文档多了", sorted(in_doc - in_src), "源码多了", sorted(in_src - in_doc))
        sys.exit(1)
    print(f"一致：{len(in_src)} 个工具")


if __name__ == "__main__":
    main()
