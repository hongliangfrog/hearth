#!/usr/bin/env python3
"""稳定性 50 轮（V3 6.3）：不重启 App，连续发 N 句话（路由 / 问答 / 工具题混合），
每 10 轮记一次内存（dumpsys meminfo 的 TOTAL PSS）和电量，最后看有没有崩溃、卡死、内存持续上涨。

用法：stability.py [--serial S] [--rounds 50] [--wait 60] [--out evals/oda/results/stability.json]
句子里不能有空格（adb 会按空格拆参数）。同一时间只跑一个 UI 自动化脚本。
"""
import argparse, json, os, re, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
sys.path.insert(0, HERE)
from chat_test import adb, dump_nodes, find_send, is_busy, is_idle_input, sent, PKG  # noqa: E402

QUESTIONS = [
    "今天有什么要我盯着的？", "这个月我花了多少钱", "帮我记一笔：午饭花了38元", "我的护照什么时候到期", "明天下午三点提醒我开会",
    "我有哪些提醒", "我还有什么事没办", "我在纠结要不要换一台新电脑，帮我分析一下", "帮我记住：车停在B2层C区", "我去年体检查出什么问题了",
]


def pss(serial):
    out = adb(serial, "shell", "dumpsys", "meminfo", PKG)
    m = re.search(r"TOTAL PSS:\s*(\d+)", out) or re.search(r"TOTAL\s+(\d+)", out)
    return int(m.group(1)) if m else None


def battery(serial):
    m = re.search(r"level: (\d+)", adb(serial, "shell", "dumpsys", "battery"))
    return int(m.group(1)) if m else None


def alive(serial):
    return bool(adb(serial, "shell", "pidof", PKG).strip())


def send(serial, text, wait):
    adb(serial, "shell", "am", "start", "-n", f"{PKG}/com.hearth.app.MainActivity", "--es", "debug_chat", text)
    nodes = []
    for _ in range(15):
        time.sleep(1.2)
        nodes = dump_nodes(serial)
        if find_send(nodes):
            break
    if not find_send(nodes):
        return False, 0.0
    time.sleep(1.5)  # 等键盘弹完再取坐标（与 chat_test 同一套判定）
    t0 = time.time()
    for _ in range(4):
        nodes = dump_nodes(serial)
        if sent(nodes, text):
            break
        btn = find_send(nodes)
        if btn:
            adb(serial, "shell", "input", "tap", str(btn[0]), str(btn[1]))
        time.sleep(2)
        if sent(dump_nodes(serial), text):
            break
    else:
        return False, time.time() - t0
    while time.time() - t0 < wait:
        time.sleep(3)
        nodes = dump_nodes(serial)
        if is_idle_input(nodes) and not is_busy(nodes) and time.time() - t0 > 6:
            return True, time.time() - t0
    return False, time.time() - t0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--rounds", type=int, default=50)
    ap.add_argument("--wait", type=int, default=60)
    ap.add_argument("--out", default=os.path.join(ROOT, "evals/oda/results/stability.json"))
    a = ap.parse_args()
    s = a.serial
    adb(s, "shell", "am", "force-stop", PKG)
    adb(s, "logcat", "-c")
    samples, lat, stuck, crashes = [], [], 0, 0
    for i in range(a.rounds):
        q = QUESTIONS[i % len(QUESTIONS)]
        ok, took = send(s, q, a.wait)
        lat.append(round(took, 1))
        stuck += not ok
        if not alive(s):
            crashes += 1
        if i % 10 == 0 or i == a.rounds - 1:
            samples.append({"round": i + 1, "pss_kb": pss(s), "battery": battery(s)})
        print(f"{i + 1:>2} {'OK ' if ok else 'BAD'} {took:5.1f}s {q}", flush=True)
    crash_log = adb(s, "logcat", "-d", "-b", "crash")
    crashes += crash_log.count(PKG)
    first, last = samples[0]["pss_kb"], samples[-1]["pss_kb"]
    growth = (last - first) / first if first and last else None
    report = {"rounds": a.rounds, "stuck": stuck, "crashes": crashes, "latency_p50": sorted(lat)[len(lat) // 2],
              "latency_p95": sorted(lat)[int(len(lat) * 0.95) - 1], "memory": samples, "pss_growth": growth}
    os.makedirs(os.path.dirname(a.out), exist_ok=True)
    json.dump(report, open(a.out, "w"), ensure_ascii=False, indent=1)
    print("==", json.dumps({k: v for k, v in report.items() if k != "memory"}, ensure_ascii=False))
    ok = crashes == 0 and stuck <= a.rounds // 25 and (growth is None or growth <= 0.2)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
