#!/data/data/com.termux/files/usr/bin/bash
#
# 开机自启（docs/R05_PLAN.md W12.2，任务 15.2）。放/链到 ~/.termux/boot/hearth-phone.sh 并 chmod +x。
#
# ⚠ 未在真机验证：Termux 的 boot 服务要求「Termux 至少被打开过一次」，并且要手机重启后才触发；
#   国产 ROM 还要在系统里允许 Termux 自启动（步骤见 App 的「手机上的 Hearth」页）。
#
# 只有一件事：拿到唤醒锁，然后把 Phone_Core 拉起来。
# 起不来就把原因留在日志里，不在这里反复重试 —— 循环重启会把手机电放光。
#
# 临时不想自启：主人自己 `touch ~/.hearth/disabled`（脚本不代劳改这个开关）。

set -uo pipefail

HEARTH_HOME="${HEARTH_HOME:-$HOME/.hearth}"
INSTALL_DIR="${HEARTH_INSTALL_DIR:-$HOME/hearth-phone}"
LAUNCHER="$INSTALL_DIR/scripts/phone/hearth-phone"

# 等 Termux 的目录就绪（刚开机时 $HOME 可能还没挂好）
for _ in 1 2 3 4 5 6 7 8 9 10; do
  [ -e "$LAUNCHER" ] && break
  sleep 2
done

if [ ! -e "$LAUNCHER" ]; then
  printf '没找到 %s，跳过自启（先在 Termux 里跑一次安装脚本）。\n' "$LAUNCHER"
  exit 0
fi

if [ -e "$HEARTH_HOME/disabled" ]; then
  printf '有 %s/disabled，按要求不自启。\n' "$HEARTH_HOME"
  exit 0
fi

# 值班期间不休眠（需求 15.5）
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock

bash "$LAUNCHER" start
