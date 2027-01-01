#!/usr/bin/env python3
"""真机/模拟器页面走查小工具：按文字点击、截图、打印当前页可见文字。

用法：
  ui_walk.py [--serial S] texts                 打印当前页所有可见文字
  ui_walk.py [--serial S] tap "文字" [--nth N]   点包含该文字的第 N 个元素（默认第一个）
  ui_walk.py [--serial S] shot 路径.png          截图
  ui_walk.py [--serial S] back                   返回键
  ui_walk.py [--serial S] swipe-up               向上滑一屏
  ui_walk.py [--serial S] launch [--brain cloud] 冷启动 App（可同时切大脑，仅调试包）
依赖 uiautomator dump；同一时间只跑一个实例。
"""
import argparse, html, re, subprocess, sys, time

PKG = "com.hearth.app.debug"


def adb(serial, *args):
    return subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=True).stdout


def dump(serial):
    adb(serial, "shell", "uiautomator", "dump", "/sdcard/ui.xml")
    xml = adb(serial, "shell", "cat", "/sdcard/ui.xml")
    nodes = []
    for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        t, d, x1, y1, x2, y2 = m.groups()
        label = html.unescape(t) or html.unescape(d)
        if label:
            nodes.append((label, int(x1), int(y1), int(x2), int(y2)))
    return nodes


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("cmd")
    ap.add_argument("arg", nargs="?")
    ap.add_argument("--nth", type=int, default=0)
    ap.add_argument("--brain")
    a = ap.parse_args()
    s = a.serial
    if a.cmd == "texts":
        for label, x1, y1, x2, y2 in dump(s):
            print(f"[{(x1 + x2) // 2},{(y1 + y2) // 2}] {label}")
    elif a.cmd == "tap":
        hits = [n for n in dump(s) if a.arg in n[0]]
        if len(hits) <= a.nth:
            print(f"没找到：{a.arg}", file=sys.stderr)
            sys.exit(1)
        label, x1, y1, x2, y2 = hits[a.nth]
        adb(s, "shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        print(f"tap {label}")
        time.sleep(1.5)
    elif a.cmd == "shot":
        with open(a.arg, "wb") as f:
            f.write(subprocess.run(["adb", "-s", s, "exec-out", "screencap", "-p"], capture_output=True).stdout)
        print(a.arg)
    elif a.cmd == "back":
        adb(s, "shell", "input", "keyevent", "4")
        time.sleep(1)
    elif a.cmd == "swipe-up":
        adb(s, "shell", "input", "swipe", "540", "1800", "540", "700", "300")
        time.sleep(1)
    elif a.cmd == "launch":
        adb(s, "shell", "am", "force-stop", PKG)
        extra = ["--es", "debug_brain", a.brain] if a.brain else []
        adb(s, "shell", "am", "start", "-n", f"{PKG}/com.hearth.app.MainActivity", *extra)
        time.sleep(6)
    else:
        print(__doc__)
        sys.exit(2)


if __name__ == "__main__":
    main()
