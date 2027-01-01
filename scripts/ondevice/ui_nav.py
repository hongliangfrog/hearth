#!/usr/bin/env python3
"""真机界面小步操作（走查用）：按文字点、读屏幕文字。每一步前确认前台是 Hearth，不是就停，绝不点别的 App。

用法：ui_nav.py tap 助手 复盘 [--expand 每周] [--read 3] [--serial S]
  tap 后面依次是要点的文字（完全相等，找不到就往下滑着找，最多 4 屏）；
  --expand 点开第一张含这段文字的卡片；--read N 最后往下读 N 屏并打印文字。
"""
import argparse, re, subprocess, sys, time

PKG = "com.hearth.app.debug"


def sh(s, *a):
    return subprocess.run(["adb", "-s", s, "shell", *a], capture_output=True, text=True).stdout


def nodes(s):
    sh(s, "uiautomator", "dump", "/sdcard/ui.xml")
    x = sh(s, "cat", "/sdcard/ui.xml")
    out = []
    for m in re.finditer(r'<node [^>]*>', x):
        n = m.group(0)
        g = lambda k: (re.search(k + r'="([^"]*)"', n) or [None, ""])[1]
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
        out.append({"text": g("text"), "desc": g("content-desc"), "pkg": g("package"), "b": tuple(map(int, b.groups())) if b else (0, 0, 0, 0)})
    return out


def front(ns):
    pk = [n["pkg"] for n in ns if n["pkg"]]
    return max(set(pk), key=pk.count) if pk else ""


def guard(ns):
    if front(ns) != PKG:
        print(f"前台不是 Hearth（{front(ns)}），停止")
        sys.exit(4)


def tap_node(s, n):
    x1, y1, x2, y2 = n["b"]
    sh(s, "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
    time.sleep(2)


def find(s, pred):
    for _ in range(5):
        ns = nodes(s)
        guard(ns)
        hit = [n for n in ns if pred(n)]
        if hit:
            return hit[0]
        sh(s, "input", "swipe", "600", "1900", "600", "1000", "300")
        time.sleep(1.2)
    return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["tap"])
    ap.add_argument("labels", nargs="*")
    ap.add_argument("--expand")
    ap.add_argument("--read", type=int, default=0)
    ap.add_argument("--serial", default="ANYXVB4118008699")
    a = ap.parse_args()
    s = a.serial
    for lab in a.labels:
        n = find(s, lambda n: n["text"] == lab or n["desc"] == lab)
        if not n:
            print(f"没找到「{lab}」")
            sys.exit(2)
        tap_node(s, n)
    if a.expand:
        n = find(s, lambda n: a.expand in n["text"])
        if not n:
            print(f"没找到含「{a.expand}」的卡片")
            sys.exit(2)
        tap_node(s, n)
    seen = []
    for i in range(a.read):
        ns = nodes(s)
        guard(ns)
        for n in sorted(ns, key=lambda n: n["b"][1]):
            t = n["text"] or n["desc"]
            if t and t not in seen:
                seen.append(t)
        sh(s, "input", "swipe", "600", "1900", "600", "1000", "300")
        time.sleep(1.2)
    if seen:
        print("\n".join(seen))


if __name__ == "__main__":
    main()
