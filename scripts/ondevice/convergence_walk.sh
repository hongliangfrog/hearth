#!/usr/bin/env bash
# 系统收敛的真实使用走查：像家人一样说几句话（云端大脑），每句截图并按期望正则判定；
# 最后拉出请求留档做出网打码抽查（D3）、跑一次家庭枢纽同步、清掉本轮测试数据。
# 用法：convergence_walk.sh [serial=emulator-5554] [输出目录=shots/conv]。句子里不能有空格（adb 按空格拆参数）。
# 退出码：6 句都 PASS 且出网明文 0 → 0；否则 1。
set -u
S="${1:-emulator-5554}"
OUT="${2:-shots/conv}"
cd "$(dirname "$0")/../.."
mkdir -p "$OUT"
LOG="$OUT/walk.log"
: > "$LOG"
SINCE=$(($(date +%s) * 1000))
echo "SINCE=$SINCE" >> "$LOG"
i=0; pass=0
# 句子<TAB>回答应匹配的正则（不绑死措辞，只看关键事实）
while IFS=$'\t' read -r q rx; do
  [ -z "$q" ] && continue
  i=$((i + 1))
  echo "### $i $q" >> "$LOG"
  if timeout 200 python3 scripts/ondevice/chat_test.py "$q" --serial "$S" --wait 150 --shot "$OUT/q$i.png" \
      --expect "$rx" --keep-xml "$OUT/q$i.xml" < /dev/null >> "$LOG" 2>&1; then
    pass=$((pass + 1))
  fi
done <<'EOF'
明天早上8点提醒我测试给妈打电话，号码13812345678	(08:00|8:00|8 ?点|八点).*提醒|提醒.*(08:00|8:00|8 ?点|八点)
家里的机器人现在在干嘛	机器人
这周五晚上7点和朋友吃饭，加到日历	日历|日程|提醒
帮我记一笔：测试加油300	300
测试证件：身份证110105199003071239，记到档案里	档案
我明天几点要给妈打电话？	08:00|8:00|8 ?点|八点
EOF
echo "走查 通过 $pass/$i" >> "$LOG"
adb -s "$S" pull /sdcard/Android/data/com.hearth.app.debug/files/trace/req.jsonl "$OUT/req.jsonl" >/dev/null 2>&1
python3 scripts/oda/privacy_check.py "$OUT/req.jsonl" >> "$LOG" 2>&1; priv=$?
# 走查日志里除了主人自己说的那句话，不能再出现完整身份证号（管家的回答、档案标题都应是打码后的）
leak=$(grep 110105199003071239 "$LOG" | grep -vc "记到档案里" || true)
echo "日志身份证明文 $leak 处" >> "$LOG"
# 回到家里：跑一次家庭枢纽同步（副本、审计摘要、备份），结果在 logcat ODA-JOB
adb -s "$S" logcat -c
adb -s "$S" shell "am start -n com.hearth.app.debug/com.hearth.app.MainActivity --es debug_job homeSync" >/dev/null
sleep 40
adb -s "$S" logcat -d -s ODA-JOB | grep -v '^-' >> "$LOG"
# 清掉本轮测试数据（标题带「测试」，或在 extra 里列出的：模型可能把「测试加油」记成「加油」、日程兜底成提醒「和朋友吃饭」）
adb -s "$S" logcat -c
adb -s "$S" shell "am start -n com.hearth.app.debug/com.hearth.app.MainActivity --es debug_cleanup run --es debug_cleanup_since $SINCE --es debug_cleanup_extra '加油|和朋友吃饭|给妈打电话'" >/dev/null
sleep 5
adb -s "$S" logcat -d -s ODA-CLEAN | grep -v '^-' >> "$LOG"
echo "DONE" >> "$LOG"
[ "$pass" = "$i" ] && [ "$priv" = 0 ] && [ "$leak" = 0 ]
