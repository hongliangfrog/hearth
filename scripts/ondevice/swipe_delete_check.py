#!/usr/bin/env python3
"""聊天列表左滑删除的真机验收：滑一条 → 行消失、提示条有「撤销」→ 点撤销行回来 → 再滑、不点撤销 → 等提示条消失、下拉刷新后行不在了。
可选 --purge 前缀1,前缀2：把标题以这些前缀开头的对话都左滑删掉（清测试数据）。每一步前确认前台是 Hearth。
用法：swipe_delete_check.py [--serial S] [--purge 测试,武汉明天]
"""
import argparse, os, subprocess, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ui_nav as U


def at_chats(s):
    """回到聊天列表并滚到最顶上（搜索框露出来）。"""
    for _ in range(5):
        ns = U.nodes(s)
        U.guard(ns)
        if any(n["text"] == "搜索聊过的内容" for n in ns) or any(n["text"] == "聊天" and n["b"][1] < 400 for n in ns):
            break
        tab = [n for n in ns if n["text"] == "聊天" and n["b"][1] > 2300]
        if tab:
            U.tap_node(s, tab[0])
        else:
            U.sh(s, "input", "keyevent", "KEYCODE_BACK")
            time.sleep(1.5)
    # 搜索框在列表外面、一直看得见，不能用它判断「到顶了」：往下拉，直到第一行连续两次不变
    prev = None
    for _ in range(25):
        U.sh(s, "input", "swipe", "600", "1300", "600", "2100", "900")  # 慢拖，不甩（甩动时读到的是半路的位置）
        time.sleep(1.2)
        ns = U.nodes(s)
        r = rows(ns)
        first = r[0]["text"] if r else None
        if first is not None and first == prev:
            return ns
        prev = first
    return U.nodes(s)


def rows(ns):
    """会话标题：列表区域里（搜索框以下，没有搜索框时从顶栏以下）、底部栏以上的宽文字。"""
    top = max([n["b"][3] for n in ns if n["text"] == "搜索聊过的内容"] or [380])
    return [n for n in ns if n["text"] and top < n["b"][1] < 2150 and n["b"][0] < 300 and not n["text"].endswith(("前", "管家"))]


def swipe(s, n):
    """只滑标题完全等于 n 的那一行：先等列表动画停（两次取到的坐标一样），滑之前再核一次手指下是不是这一行。
    20261030 事故：删完一行马上取坐标，列表还在往上移，下一次滑到了主人的真实对话上。"""
    want = n["text"]
    prev = None
    for _ in range(6):
        time.sleep(0.8)
        ns = U.nodes(s)
        U.guard(ns)
        hit = [m for m in ns if m["text"] == want]
        if len(hit) != 1:
            raise SystemExit(f"找不到唯一的「{want}」，不滑")
        if hit[0]["b"] == prev:
            break
        prev = hit[0]["b"]
    else:
        raise SystemExit("列表一直在动，不滑")
    x1, y1, x2, y2 = prev
    y = (y1 + y2) // 2
    under = [m for m in ns if m["text"] and m["b"][1] <= y <= m["b"][3] and m["b"][0] < 600 < m["b"][2] and m["text"] != want and m["b"][2] - m["b"][0] > 250]
    if under:
        raise SystemExit(f"手指下还有别的文字 {under[0]['text'][:20]}，不滑")
    U.sh(s, "input", "swipe", "1100", str(y), "150", str(y), "300")
    time.sleep(0.6)
    return U.nodes(s)


def main():
    """只测脚本自己刚建的那条对话：建好后列表第一行就是它，记下标题，之后只认这个标题。
    撤销后行没回来就立刻停，不做第 3 步（20261031 事故：撤销后的行看不见，第二次左滑落到了主人的真实对话上）。
    不再提供批量删除。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="ANYXVB4118008699")
    a = ap.parse_args()
    s = a.serial
    # 2.0 起聊天页是每位智能体一个会话、「+」是拉群：「新建一个对话再左滑」不适用了，
    # 发出去的测试句会落进大总管的会话（真机 20261101）。左滑删除改由 team_walk.py 在它自己建的测试群上验。
    print("2.0 起左滑删除由 scripts/ondevice/team_walk.py 验（测试群上左滑、撤销、真删），这个脚本不再跑")
    sys.exit(2)
    before = set(all_titles_of(s))
    marker = "测试左滑" + str(int(time.time()))[-5:]
    subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), "chat_test.py"), marker, "--serial", s, "--wait", "60"],
                   stdin=subprocess.DEVNULL, capture_output=True, timeout=200)
    time.sleep(8)  # 等自动标题写完
    U.sh(s, "input", "keyevent", "KEYCODE_BACK")
    time.sleep(2)
    after = all_titles_of(s)
    new = [t for t in after if t not in before]
    if len(new) != 1:
        print(f"新建的对话不是正好一条：{new}，不测")
        sys.exit(2)
    t = new[0]
    others = sorted(x for x in after if x != t)
    print("测试对话：", t)
    ns = at_chats(s)
    top_rows = rows(ns)
    if not top_rows or top_rows[0]["text"] != t:
        print("测试对话不在第一行，不测")
        sys.exit(2)
    ns = swipe(s, top_rows[0])
    txt = [n["text"] for n in ns]
    undo = [n for n in ns if n["text"] == "撤销"]
    ok1 = t not in txt and bool(undo)
    print(f"1 左滑：行消失={t not in txt} 撤销键={bool(undo)}")
    if not ok1:
        print("判定=FAIL"); sys.exit(1)
    x1, y1, x2, y2 = undo[0]["b"]
    U.sh(s, "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
    time.sleep(2)
    ok2 = t in [n["text"] for n in rows(U.nodes(s))]
    print(f"2 撤销：行回来={ok2}")
    if not ok2:
        print("撤销后行没回来：停在这里，不再滑（防止滑到别的对话上）")
        print("判定=FAIL"); sys.exit(1)
    time.sleep(1.5)
    ns = at_chats(s)
    top_rows = rows(ns)
    if not top_rows or top_rows[0]["text"] != t:
        print("撤销后测试对话不在第一行，不再滑"); print("判定=FAIL"); sys.exit(1)
    swipe(s, top_rows[0])
    time.sleep(13)
    subprocess.run(["adb", "-s", s, "shell", "am", "force-stop", "com.hearth.app.debug"])
    subprocess.run(["adb", "-s", s, "shell", "monkey", "-p", "com.hearth.app.debug", "-c", "android.intent.category.LAUNCHER", "1"], capture_output=True)
    time.sleep(6)
    now = all_titles_of(s)
    lost = [x for x in others if x not in now]
    ok3 = t not in now and not lost
    print(f"3 真删：测试对话还在={t in now}；其他对话少了 {lost}")
    print("判定=" + ("PASS" if ok3 else "FAIL"))
    sys.exit(0 if ok3 else 1)


def all_titles_of(s):
    """从顶上往下一屏一屏读完整个列表的标题。"""
    at_chats(s)
    seen, same = [], 0
    for _ in range(40):
        ns = U.nodes(s); U.guard(ns); new = 0
        for n in sorted(rows(ns), key=lambda n: n["b"][1]):
            x = n["text"]
            if x not in seen and not (x[:1].isdigit() and ("月" in x[:4] or ":" in x[:3])):
                seen.append(x); new += 1
        same = same + 1 if new == 0 else 0
        if same >= 3:
            break
        U.sh(s, "input", "swipe", "600", "1900", "600", "1300", "900"); time.sleep(1.2)
    at_chats(s)
    return seen


if __name__ == "__main__":
    main()
