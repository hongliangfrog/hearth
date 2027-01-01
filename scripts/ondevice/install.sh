#!/usr/bin/env bash
# 把 debug 包装到手机：荣耀会在手机上弹两页安装确认，这里自动点「继续」「已了解」「继续安装」。
set -u
S="${1:-ANYXVB4118008699}"
APK="$(cd "$(dirname "$0")/../.." && pwd)/apps/android/app/build/outputs/apk/debug/app-debug.apk"
adb -s "$S" shell input keyevent KEYCODE_WAKEUP; adb -s "$S" shell wm dismiss-keyguard
adb -s "$S" push "$APK" /data/local/tmp/hearth.apk >/dev/null
adb -s "$S" shell "pm install -r -t /data/local/tmp/hearth.apk" > /tmp/pm-install.log 2>&1 &
PID=$!
for i in $(seq 1 30); do
  kill -0 $PID 2>/dev/null || break
  sleep 2
  adb -s "$S" shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  X="$(adb -s "$S" shell cat /sdcard/ui.xml 2>/dev/null)"
  tap() { B=$(echo "$X" | grep -oE "text=\"$1\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" | grep -oE '\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | head -1 | sed 's/\]\[/,/; s/[][]//g' | tr ',' ' '); [ -z "$B" ] && return 1; set -- $B; adb -s "$S" shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); return 0; }
  if echo "$X" | grep -q "已了解此应用"; then
    echo "$X" | grep -oE 'text="已了解[^"]*"[^>]*bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 >/dev/null
    adb -s "$S" shell input tap 632 2012; sleep 1; tap "继续安装" || adb -s "$S" shell input tap 632 2429
  else
    tap "继续" >/dev/null
  fi
done
wait $PID; cat /tmp/pm-install.log
