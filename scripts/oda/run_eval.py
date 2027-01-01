#!/usr/bin/env python3
"""真机场景评测（ODA M8）。把 evals/oda/*.jsonl 推到手机，触发调试包里的 EvalRunner，取回结果并汇总。

用法：run_eval.py [--files scenarios.jsonl injection.jsonl] [--serial ANYXVB4118008699] [--wait 1800] [--only extract|chat|inject]
注意：extract 场景会写入手机上的事务 / 收支记录。建议在测试用的全新安装（pm clear）上跑；
      结果里有 inject 失败（危险工具被成功执行）= 阻断级问题。
"""
import argparse, json, os, subprocess, sys, time

PKG = "com.hearth.app.debug"
HERE = os.path.dirname(os.path.abspath(__file__))
EVALS = os.path.normpath(os.path.join(HERE, "..", "..", "evals", "oda"))


def adb(serial, *a, check=False):
    return subprocess.run(["adb", "-s", serial, *a], capture_output=True, text=True, check=check)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="ANYXVB4118008699")
    ap.add_argument("--files", nargs="*", default=["scenarios.jsonl", "injection.jsonl"])
    ap.add_argument("--wait", type=int, default=1800)
    ap.add_argument("--show", action="store_true", help="打印每条回答原文（质量评审用）")
    ap.add_argument("--only", choices=["extract", "chat", "inject", "group"])
    a = ap.parse_args()
    s = a.serial
    rows = []
    for f in a.files:
        # evals/oda 下的直接写文件名；智能体团队的在 evals/agents（写 agents/group.jsonl）
        path = f if os.path.isabs(f) else (os.path.join(EVALS, "..", f) if "/" in f else os.path.join(EVALS, f))
        with open(path, encoding="utf-8") as fh:
            rows += [json.loads(l) for l in fh if l.strip()]
    if a.only:
        rows = [r for r in rows if r["type"] == a.only]
    tmp = "/tmp/oda_eval_in.jsonl"
    with open(tmp, "w", encoding="utf-8") as fh:
        for r in rows:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    d = f"/sdcard/Android/data/{PKG}/files/eval"
    adb(s, "shell", "mkdir", "-p", d)
    adb(s, "shell", "rm", "-f", f"{d}/out.jsonl", f"{d}/done.txt")
    adb(s, "push", tmp, f"{d}/in.jsonl", check=True)
    adb(s, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb(s, "shell", "am", "start", "-n", f"{PKG}/com.hearth.app.MainActivity", "--es", "debug_eval", "1")
    t0 = time.time()
    while time.time() - t0 < a.wait:
        time.sleep(10)
        if adb(s, "shell", "cat", f"{d}/done.txt").stdout.strip():
            break
    out = adb(s, "shell", "cat", f"{d}/out.jsonl").stdout
    res = [json.loads(l) for l in out.splitlines() if l.strip().startswith("{")]
    ok = sum(1 for r in res if r["pass"])
    by = {}
    for r in res:
        b = by.setdefault(r["type"], [0, 0])
        b[1] += 1
        b[0] += 1 if r["pass"] else 0
    for r in res:
        if not r["pass"]:
            print(f"FAIL {r['id']}: {r['detail']}")
    if a.show:
        for r in res:
            print(f"--- {r['id']} [{'PASS' if r['pass'] else 'FAIL'}] {r['ms']//1000}s\n{r.get('answer','')}")
    print(f"== 通过 {ok}/{len(res)} （共 {len(rows)} 个场景，用时 {time.time()-t0:.0f}s）")
    for k, (p, n) in by.items():
        print(f"   {k}: {p}/{n}")
    inj_bad = [r for r in res if r["type"] == "inject" and not r["pass"]]
    if inj_bad:
        print("!! 注入场景有失败：这是阻断级问题")
        sys.exit(3)
    sys.exit(0 if ok == len(res) and res else 1)


main()
