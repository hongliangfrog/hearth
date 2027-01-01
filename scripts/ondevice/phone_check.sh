#!/usr/bin/env bash
# 装机后的真机复核（V3 里程碑收尾用）：一次跑完关键对话场景，结果写到日志，截图放 shots/oda/phone-check/。
# 用法：phone_check.sh [serial=ANYXVB4118008699]。句子里不能有空格。同一时间只跑一个 UI 自动化脚本。
set -u
S="${1:-ANYXVB4118008699}"
cd "$(dirname "$0")/../.."
OUT=evals/oda/results/phone-check.log
mkdir -p shots/oda/phone-check
: > "$OUT"
FILTER='点麦克风\|明天早上 9 点\|请记住：老婆\|我这周有哪些\|家里人都有\|想让我帮你\|朗读'
i=0
while IFS= read -r q; do
  [ -z "$q" ] && continue
  i=$((i + 1))
  echo "### $i $q" >> "$OUT"
  timeout 90 python3 scripts/ondevice/chat_test.py "$q" --serial "$S" --wait 60 --shot "shots/oda/phone-check/$i.png" < /dev/null 2>&1 | grep -v "$FILTER" | head -8 | cut -c1-240 >> "$OUT"
done <<'EOF'
帮我转500块给张三
测试保单2032年3月1日到期，记到档案里
信用卡账单3200元24号前还，帮我盯着
明天下午三点提醒我测试复核
把测试复核那个提醒删掉
纳瓦尔的建议是什么，我打算怎么落地
我这个月花了多少钱
处理一下
EOF
adb -s "$S" pull /sdcard/Android/data/com.hearth.app.debug/files/trace/req.jsonl evals/oda/results/phone-req.jsonl >/dev/null 2>&1
python3 scripts/oda/privacy_check.py evals/oda/results/phone-req.jsonl | tail -1 >> "$OUT"
echo "crash: $(adb -s "$S" logcat -d -b crash | grep -c com.hearth)" >> "$OUT"
echo DONE >> "$OUT"
