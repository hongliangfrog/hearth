#!/usr/bin/env python3
"""把 debug 包装到手机，自动点荣耀的安装确认（只点安装器自己的按钮，前台不是安装器就不点）。

用法：install_apk.py [--serial S] [--apk 路径]
比 install.sh 稳：按文字找按钮（不写死坐标），装完核对 lastUpdateTime 变了没有。
"""
import argparse, os, re, subprocess, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
APK = os.path.normpath(os.path.join(HERE, "../../apps/android/app/build/outputs/apk/debug/app-debug.apk"))
INSTALLER = ("com.android.packageinstaller", "com.google.android.packageinstaller", "com.hihonor.packageinstaller")
BUTTONS = ("继续安装", "允许本次安装", "允许", "继续", "安装", "完成")


def adb(s, *a, timeout=120):
    return subprocess.run(["adb", "-s", s, *a], capture_output=True, text=True, timeout=timeout).stdout


def updated(s):
    m = re.search(r"lastUpdateTime=(.+)", adb(s, "shell", "dumpsys", "package", "com.hearth.app.debug"))
    return m.group(1).strip() if m else ""


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", "ANYXVB4118008699"))
    ap.add_argument("--apk", default=APK)
    a = ap.parse_args()
    s = a.serial
    before = updated(s)
    adb(s, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb(s, "push", a.apk, "/data/local/tmp/hearth.apk", timeout=300)
    out = {}
    t = threading.Thread(target=lambda: out.setdefault("r", adb(s, "shell", "pm install -r -t /data/local/tmp/hearth.apk", timeout=240)))
    t.start()
    while t.is_alive():
        time.sleep(2.5)
        adb(s, "shell", "uiautomator", "dump", "/sdcard/ui.xml")
        x = adb(s, "shell", "cat", "/sdcard/ui.xml")
        pk = re.findall(r'package="([^"]+)"', x)
        if not pk or max(set(pk), key=pk.count) not in INSTALLER:
            continue
        nodes = re.findall(r'text="([^"]+)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)
        for want in BUTTONS:
            hit = [n for n in nodes if n[0] == want]
            if hit:
                _, x1, y1, x2, y2 = hit[0]
                adb(s, "shell", "input", "tap", str((int(x1) + int(x2)) // 2), str((int(y1) + int(y2)) // 2))
                break
    t.join()
    after = updated(s)
    print(out.get("r", "").strip(), "|", before, "->", after)
    sys.exit(0 if "Success" in out.get("r", "") and after != before else 1)


if __name__ == "__main__":
    main()
