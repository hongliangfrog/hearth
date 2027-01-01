#!/usr/bin/env python3
"""真机请求 vs 电脑回放请求 逐项比对（V3 0.8 / D8）。
用法：
  adb -s <serial> pull /sdcard/Android/data/com.hearth.app.debug/files/trace/req.jsonl phone.jsonl
  replay.py --q "同一句话" --dump-req pc.jsonl
  trace_diff.py phone.jsonl pc.jsonl [--phone-index -1] [--pc-index 0]
比较：系统提示词（按行）、历史条数与角色序列、工具名集合、最后一条用户话。不打印 Key（两边文件里本来就没有）。
"""
import argparse, difflib, json, re


def load(path, idx):
    rows = [json.loads(l) for l in open(path, encoding="utf-8") if l.strip()]
    return rows[idx]


def system(r):
    m = [x for x in r["messages"] if x.get("role") == "system"]
    return m[0]["content"] if m else ""


def norm(t):
    # 时间和日期两边必然不同，先抹掉再比
    t = re.sub(r"20\d\d-\d\d-\d\d( \d\d:\d\d)?( 星期.)?", "<DATE>", t)
    return t


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("phone"); ap.add_argument("pc")
    ap.add_argument("--phone-index", type=int, default=-1)
    ap.add_argument("--pc-index", type=int, default=0)
    a = ap.parse_args()
    p, c = load(a.phone, a.phone_index), load(a.pc, a.pc_index)
    print("== 角色序列")
    print(" 手机:", [m["role"] for m in p["messages"]])
    print(" 电脑:", [m["role"] for m in c["messages"]])
    print("== 最后一条用户话")
    lu = lambda r: next((m["content"] for m in reversed(r["messages"]) if m["role"] == "user"), "")
    print(" 手机:", str(lu(p))[:120]); print(" 电脑:", str(lu(c))[:120])
    tp, tc = set(p.get("tools", [])), set(c.get("tools", []))
    print(f"== 工具 手机 {len(tp)} 个 / 电脑 {len(tc)} 个")
    if tp - tc: print(" 只在手机:", sorted(tp - tc))
    if tc - tp: print(" 只在电脑:", sorted(tc - tp))
    print("== 系统提示词差异（日期已抹平）")
    d = list(difflib.unified_diff(norm(system(c)).splitlines(), norm(system(p)).splitlines(), "电脑", "手机", lineterm="", n=0))
    print("\n".join(d[:200]) if d else " 完全一致")


if __name__ == "__main__":
    main()
