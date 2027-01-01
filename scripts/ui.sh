#!/usr/bin/env bash
# 模拟器走查辅助：截图 + 列出可见文字与可点击元素（中心坐标）。
#   scripts/ui.sh shot <name>       截图到 .toolchain/shots/<name>.png，并列出界面文字
#   scripts/ui.sh tap <x> <y>       点按
#   scripts/ui.sh text "<文字>"      点按包含该文字的第一个元素
#   scripts/ui.sh back              返回
set -euo pipefail
cd "$(dirname "$0")/.."
. .toolchain/env.sh

# 每个节点一行：文字或描述 + 中心坐标
nodes() {
  adb exec-out uiautomator dump /dev/tty 2>/dev/null | tr '>' '\n' | grep '<node' | while IFS= read -r n; do
    t=$(sed -nE 's/.* text="([^"]*)".*/\1/p' <<<"$n")
    d=$(sed -nE 's/.* content-desc="([^"]*)".*/\1/p' <<<"$n")
    label="${t:-$d}"
    [ -z "$label" ] && continue
    read -r x1 y1 x2 y2 < <(sed -nE 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/p' <<<"$n")
    echo "$label|$(((x1 + x2) / 2))|$(((y1 + y2) / 2))"
  done
}

case "${1:-}" in
  shot)
    adb exec-out screencap -p > ".toolchain/shots/${2:-now}.png"
    nodes | awk -F'|' '{ printf "%s (%s,%s)\n", $1, $2, $3 }'
    ;;
  tap) adb shell input tap "$2" "$3" ;;
  text)
    hit=$(nodes | grep -F -- "$2" | head -1 || true)
    [ -z "$hit" ] && { echo "未找到：$2"; exit 1; }
    adb shell input tap "$(cut -d'|' -f2 <<<"$hit")" "$(cut -d'|' -f3 <<<"$hit")"
    ;;
  back) adb shell input keyevent KEYCODE_BACK ;;
  *) echo "用法：$0 shot|tap|text|back"; exit 2 ;;
esac
