#!/usr/bin/env bash
# 模拟器造测试数据：用云端大脑在对话里说几句话（句子里不能有空格，adb 会按空格拆参数），再发一条快递短信。
# 用法：seed_emulator.sh [serial=emulator-5554] [输出日志]
set -u
S="${1:-emulator-5554}"
LOG="${2:-/data/workspace/ai_lm/ai_app/shots/oda/tabs/seed.log}"
cd "$(dirname "$0")/../.."
: > "$LOG"
for q in \
  "驾照2026年10月23日到期，记到档案里" \
  "女儿对花生过敏，记到档案里" \
  "帮我记一笔：午饭花了38元" \
  "帮我记一笔：打车花了26元" \
  "帮我记一笔：超市买菜花了156元" \
  "帮我记一笔：咖啡花了32元" \
  "帮我记一笔：加油花了300元" \
  "我想今年学会游泳，帮我定个计划" \
  "物业费860元要在25号前交，帮我盯着"; do
  echo "### $q" >> "$LOG"
  python3 scripts/ondevice/chat_test.py "$q" --serial "$S" --wait 90 >> "$LOG" 2>&1
done
# 快递短信：走真实的短信接收 → 入库 → 抽取事项
adb -s "$S" emu sms send 95338 "【菜鸟驿站】您的包裹已到幸福小区东门驿站，取件码8-3-2046，请今天18:00前取件" >> "$LOG" 2>&1
echo DONE >> "$LOG"
