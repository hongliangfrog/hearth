#!/usr/bin/env python3
"""真机 / 模拟器对话自测：开新对话 → 填入文字 → 发送 → 等回复 → 打印对话 + 耗时 + 截图。

用法：chat_test.py "问题" [--shot 路径.png] [--wait 180] [--serial S] [--expect 正则] [--keep-xml 路径]
依赖调试包里的 debug_chat 入口（adb 打不出中文）。

判定（走查 20261028 修过：原来只认占位「点击输入…」、发送键坐标只取一次，占位改了 / 键盘弹起后就假失败）：
- 发出去了 = 输入框里不再是这句话，且界面上出现了这句话的用户气泡；每次点击前重新找「发送」键坐标，最多点 4 次。
- 答完了 = 不在思考 / 生成（没有「停止」「正在思考」），且连续两次界面文字一样。
- 中途跳到别的 App（日历新建页、短信编辑页）：记一行「外部页面：包名」、另存截图，再切回 Hearth 继续等。
- --expect：把回答文字拼起来匹配正则，打印 判定=PASS|FAIL（FAIL 退出码 1）。发送失败退出码 3。
"""
import argparse, os, re, subprocess, sys, time
import xml.etree.ElementTree as ET

PKG = "com.hearth.app.debug"
ACT = f"{PKG}/com.hearth.app.MainActivity"
# 输入框空闲时的占位（新旧两版都认），stability.py 也用
IDLE_HINTS = ("说点什么", "点击输入")
BUSY_DESC = ("停止", "停止生成", "正在思考")
# 固定 UI 文字：收集回答时排除
CHROME = {"朗读", "发送", "返回", "附一张图片", "复制", "重试", "有用", "没用"}


def adb(serial, *args, check=False):
    return subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=True, check=check).stdout


def _bounds(b):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", b or "")
    return tuple(int(x) for x in m.groups()) if m else (0, 0, 0, 0)


def dump_nodes(serial):
    """界面节点：dict(text, desc, cls, pkg, x1, y1, x2, y2)。XML 解析，不靠属性顺序。"""
    adb(serial, "shell", "uiautomator", "dump", "/sdcard/ui.xml")
    raw = adb(serial, "shell", "cat", "/sdcard/ui.xml")
    dump_nodes.last_xml = raw
    try:
        root = ET.fromstring(raw[raw.find("<?xml"):] if "<?xml" in raw else raw)
    except ET.ParseError:
        return []
    out = []
    for n in root.iter("node"):
        x1, y1, x2, y2 = _bounds(n.get("bounds"))
        out.append({"text": n.get("text") or "", "desc": n.get("content-desc") or "", "cls": n.get("class") or "",
                    "pkg": n.get("package") or "", "x1": x1, "y1": y1, "x2": x2, "y2": y2})
    return out


dump_nodes.last_xml = ""


def dump(serial):
    """旧接口（ui_walk.py / stability.py 等用）：(text, desc, x1, y1, x2, y2)。"""
    return [(n["text"], n["desc"], n["x1"], n["y1"], n["x2"], n["y2"]) for n in dump_nodes(serial)]


def is_busy(nodes):
    return any(n["desc"] in BUSY_DESC for n in nodes) or any("思考" in n["text"] and len(n["text"]) < 8 for n in nodes)


def input_text(nodes):
    for n in nodes:
        if "EditText" in n["cls"]:
            return n["text"]
    return ""


def is_idle_input(nodes):
    t = input_text(nodes)
    return t == "" or any(t.startswith(h) for h in IDLE_HINTS)


def sent(nodes, q):
    """这句话已经发出：输入框里不是它，且有一个非输入框节点的文字就是它（用户气泡）；
    或者前台已经换成了别的 App（工具打开了日历新建页 / 短信编辑页——那一定是发出去之后的事）。"""
    fg = foreground_pkg(nodes)
    if fg and fg != PKG and not fg.startswith("com.android.systemui"):
        return True
    if input_text(nodes).strip() == q.strip():
        return False
    return any(n["text"].strip() == q.strip() and "EditText" not in n["cls"] for n in nodes) or is_busy(nodes)


def foreground_pkg(nodes):
    pk = [n["pkg"] for n in nodes if n["pkg"]]
    return max(set(pk), key=pk.count) if pk else ""


def find_send(nodes):
    # 只认 Hearth 自己的发送键：前台若是微信等别的 App，绝不能点到它的「发送」
    for n in nodes:
        if n["desc"] == "发送" and n["pkg"] == PKG:
            return (n["x1"] + n["x2"]) // 2, (n["y1"] + n["y2"]) // 2
    return None


# 工具会主动打开的外部页面（日历新建、短信 / 电话草稿、联系人）：截图留证；其他 App 一律不截，免得拍到主人的私人内容
EXT_SHOT_OK = re.compile(r"calendar|mms|messag|contacts|dialer|incallui", re.I)


def hearth_front(serial):
    """前台是不是 Hearth（截图、滑动前都要确认）。"""
    fg = foreground_pkg(dump_nodes(serial))
    return fg == PKG


def screenshot(serial, path, force=False):
    if not force and not hearth_front(serial):
        print(f"跳过截图：前台不是 Hearth（{path}）")
        return
    png = subprocess.run(["adb", "-s", serial, "exec-out", "screencap", "-p"], capture_output=True).stdout
    open(path, "wb").write(png)


def answer_text(nodes, q):
    """用户气泡之后的文字（去掉固定 UI 文字和输入框）。"""
    ys = [n["y1"] for n in nodes if n["text"].strip() == q.strip() and "EditText" not in n["cls"]]
    top = min(ys) if ys else 330
    parts = []
    for n in sorted(nodes, key=lambda n: (n["y1"], n["x1"])):
        t = n["text"].strip()
        if not t or n["y1"] <= top or "EditText" in n["cls"] or t in CHROME or t == q.strip():
            continue
        if any(t.startswith(h) for h in IDLE_HINTS):
            continue
        parts.append(t)
    return " ".join(parts)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("text")
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", "ANYXVB4118008699"))
    ap.add_argument("--wait", type=int, default=180)
    ap.add_argument("--shot")
    ap.add_argument("--expect", help="回答应匹配的正则")
    ap.add_argument("--keep-xml", help="失败时保存最后一份界面 XML")
    a = ap.parse_args()
    s, q = a.serial, a.text
    adb(s, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb(s, "shell", "am", "force-stop", PKG)
    adb(s, "shell", "am", "start", "-n", ACT, "--es", "debug_chat", q)
    nodes = []
    for _ in range(20):
        time.sleep(1.5)
        nodes = dump_nodes(s)
        if find_send(nodes):
            break
    if not find_send(nodes):
        print("没找到发送按钮（对话页没打开？）")
        sys.exit(2)
    time.sleep(1.5)  # 等键盘弹完、输入条上移，再取坐标
    t0 = time.time()
    ok_sent = False
    for attempt in range(4):
        nodes = dump_nodes(s)
        if sent(nodes, q):
            ok_sent = True
            break
        btn = find_send(nodes)
        if btn:
            adb(s, "shell", "input", "tap", str(btn[0]), str(btn[1]))
        time.sleep(2)
        if sent(dump_nodes(s), q):
            ok_sent = True
            break
    if not ok_sent:
        print(f"=== 发送失败（点了 4 次，输入框里还是这句话）")
        if a.shot:
            screenshot(s, a.shot)
        if a.keep_xml:
            open(a.keep_xml, "w").write(dump_nodes.last_xml)
        sys.exit(3)
    done, prev, ext_seen = False, None, set()
    while time.time() - t0 < a.wait:
        time.sleep(3)
        nodes = dump_nodes(s)
        fg = foreground_pkg(nodes)
        if fg and fg != PKG and not fg.startswith("com.android.systemui"):
            if fg not in ext_seen:
                ext_seen.add(fg)
                print(f"外部页面：{fg}")
                if a.shot and EXT_SHOT_OK.search(fg):
                    screenshot(s, a.shot.replace(".png", "-ext.png"), force=True)
            adb(s, "shell", "am", "start", "-n", ACT)
            continue
        if is_busy(nodes) or not is_idle_input(nodes):
            prev = None
            continue
        cur = answer_text(nodes, q)
        if cur and cur == prev and time.time() - t0 > 6:
            done = True
            break
        prev = cur
    took = time.time() - t0
    if a.shot:
        screenshot(s, a.shot)
    answer = answer_text(dump_nodes(s), q)
    # 把整段对话滚动收集
    seen, lines = set(), []
    for _ in range(6):
        cur_nodes = dump_nodes(s)
        if foreground_pkg(cur_nodes) != PKG:
            print("前台不是 Hearth，停止滚动收集")
            break
        for n in sorted(cur_nodes, key=lambda n: n["y1"]):
            t = n["text"]
            if t and len(t) > 1 and t not in seen and 330 < n["y1"] < 2400 and "EditText" not in n["cls"]:
                seen.add(t)
                lines.append(t)
        adb(s, "shell", "input", "swipe", "600", "900", "600", "1700", "250")
        time.sleep(0.8)
    print(f"=== 耗时 {took:.1f}s  完成={done}")
    for t in lines:
        print(" |", t.replace("\n", " ")[:600])
    if a.expect:
        whole = answer + " " + " ".join(lines)
        ok = done and re.search(a.expect, whole) is not None
        print(f"判定={'PASS' if ok else 'FAIL'}  期望 /{a.expect}/")
        if not ok:
            if a.keep_xml:
                open(a.keep_xml, "w").write(dump_nodes.last_xml)
            sys.exit(1)


if __name__ == "__main__":
    main()
