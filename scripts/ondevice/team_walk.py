#!/usr/bin/env python3
"""2.0 智能体团队的真机走查：聊天列表 → 大总管 → 团队页 → 资料卡 → 建一个测试群、@ 一位同事说一句 → 小结卡点「改一下」
→ 左滑删群（先撤销、再真删）→ 历史对话。每步截图到 --out 目录。只动脚本自己建的测试群（群名带 walk 和时间）。
用法：team_walk.py [--serial S] [--out /tmp/v2]
"""
import argparse, os, re, subprocess, sys, time

S = "ANYXVB4118008699"
PKG = "com.hearth.app.debug"


def adb(*a, timeout=60):
    return subprocess.run(["adb", "-s", S, *a], capture_output=True, text=True, timeout=timeout).stdout


def nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    x = adb("shell", "cat", "/sdcard/ui.xml")
    out = []
    for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x):
        out.append({"text": m.group(1), "desc": m.group(2), "b": tuple(int(m.group(i)) for i in range(3, 7)), "pkg_ok": True})
    if PKG not in x:
        raise SystemExit("前台不是 Hearth，停")
    return out


def find(ns, text=None, desc=None, contains=None):
    for n in ns:
        if text is not None and n["text"] == text:
            return n
        if desc is not None and n["desc"] == desc:
            return n
        if contains is not None and contains in n["text"]:
            return n
    return None


def tap(n, dy=0):
    x1, y1, x2, y2 = n["b"]
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2 + dy))
    time.sleep(1.5)


def shot(out, name):
    p = os.path.join(out, name + ".png")
    with open(p, "wb") as f:
        f.write(subprocess.run(["adb", "-s", S, "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout)
    print("截图", p)


def to_chats():
    for _ in range(6):
        ns = nodes()
        if find(ns, text="搜索聊过的内容"):
            return ns
        tab = [n for n in ns if n["text"] == "聊天" and n["b"][1] > 2300]
        if tab:
            tap(tab[0])
        else:
            adb("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(1.2)
    raise SystemExit("回不到聊天列表")


def main():
    global S
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=S)
    ap.add_argument("--out", default="/tmp/v2")
    a = ap.parse_args()
    S = a.serial
    os.makedirs(a.out, exist_ok=True)
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "am", "start", "-n", f"{PKG}/com.hearth.app.MainActivity")
    time.sleep(3)
    ns = to_chats()
    shot(a.out, "1-chats")
    # 大总管（2.0 说明）
    tap(find(ns, text="大总管")); time.sleep(1.5)
    shot(a.out, "2-chief")
    ns = to_chats()
    # 团队页 + 资料卡
    tap([n for n in ns if n["text"] == "团队" and n["b"][1] > 2300][0]); time.sleep(1.5)
    shot(a.out, "3-team")
    tap(find(nodes(), text="健康营养师")); time.sleep(2)
    shot(a.out, "4-profile")
    ns = to_chats()
    # 建测试群：+ → 选学习教练 → 群名 → 建群
    tap(find(ns, desc="发起群聊")); time.sleep(1.5)
    ns = nodes()
    shot(a.out, "5-newgroup")
    picks = sorted([n for n in ns if n["text"] == "学习教练"], key=lambda n: -n["b"][1])
    tap(picks[0])
    name = "walk" + str(int(time.time()))[-5:]
    field = None
    for _ in range(4):
        ns = nodes()
        field = find(ns, text="群名（可不填）") or find(ns, contains="群名")
        if field and field["b"][3] < 2400:
            break
        adb("shell", "input", "swipe", "600", "2200", "600", "1400", "600"); time.sleep(1)  # 弹窗里往上滚
    if not field:
        raise SystemExit("没找到群名输入框")
    tap(field)
    adb("shell", "input", "text", name); time.sleep(1)
    adb("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(1)  # 收起键盘
    btn = find(nodes(), contains="建群（")
    if not btn:
        raise SystemExit("没找到建群按钮")
    tap(btn); time.sleep(2.5)
    # 群里 @ 学习教练 说一句（adb 只能打英文：@ 栏点名字，再补一句英文）
    ns = nodes()
    chip = [n for n in ns if n["text"] == "学习教练" and n["b"][1] > 1500]
    if chip:
        tap(chip[-1])
    adb("shell", "input", "text", "I%sread%s120%spages%sof%sXiaodao%sEconomics%stoday,%splease%slog%sit"); time.sleep(1)
    send = find(nodes(), desc="发送")
    tap(send)
    for _ in range(30):
        time.sleep(3)
        ns = nodes()
        if find(ns, text="改一下") or (find(ns, contains="学习教练") and not find(ns, contains="正在输入")):
            break
    time.sleep(2)
    shot(a.out, "6-group")
    ns = nodes()
    rv = find(ns, text="改一下")
    if rv:
        tap(rv); time.sleep(2)  # 测试用的提议不办
        shot(a.out, "7-group-revised")
    # 回列表，左滑删测试群：先撤销，再真删
    ns = to_chats()
    title = f"{name}（2）"
    row = find(ns, text=title)
    if not row:
        raise SystemExit(f"列表里没找到测试群 {title}")
    y = (row["b"][1] + row["b"][3]) // 2
    adb("shell", "input", "swipe", "1100", str(y), "150", str(y), "300"); time.sleep(1)
    ns = nodes()
    undo = find(ns, text="撤销")
    gone = not find(ns, text=title)
    print(f"左滑：行消失={gone} 撤销键={bool(undo)}")
    if not (gone and undo):
        raise SystemExit("左滑没按预期，停")
    tap(undo); time.sleep(2)
    back = bool(find(nodes(), text=title))
    print(f"撤销：行回来={back}")
    if not back:
        raise SystemExit("撤销后行没回来，停")
    row = find(nodes(), text=title)
    y = (row["b"][1] + row["b"][3]) // 2
    adb("shell", "input", "swipe", "1100", str(y), "150", str(y), "300")
    time.sleep(13)
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
    time.sleep(5)
    ns = to_chats()
    still = bool(find(ns, text=title))
    print(f"真删：测试群还在={still}")
    # 历史对话（列表最下面）
    for _ in range(8):
        adb("shell", "input", "swipe", "600", "1900", "600", "900", "500"); time.sleep(1)
    ns = nodes()
    f = find(ns, text="历史对话")
    if f:
        shot(a.out, "8-chats-bottom")
        tap(f); time.sleep(2)
        shot(a.out, "9-topics")
    to_chats()
    print("走查=" + ("PASS" if not still else "FAIL"))


if __name__ == "__main__":
    main()
