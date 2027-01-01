#!/usr/bin/env bash
# 电脑端全量回放：三套题各跑 N 遍，汇总通过率（判断稳定性，不看单次运气）。
# 用法：run_all.sh [N=2] [输出目录=/data/workspace/ai_lm/ai_app/evals/oda/results/replay]
set -u
N="${1:-2}"
OUT="${2:-/data/workspace/ai_lm/ai_app/evals/oda/results/replay}"
cd "$(dirname "$0")"
mkdir -p "$OUT"
for suite in route qa holdout; do
  for i in $(seq 1 "$N"); do
    python3 -u replay.py --suite "$suite" > "$OUT/$suite-$i.log" 2>&1
  done
done
for suite in route qa holdout; do
  for i in $(seq 1 "$N"); do
    printf "%-8s #%s  " "$suite" "$i"; grep "^==" "$OUT/$suite-$i.log" || echo "(没有结果)"
  done
done > "$OUT/summary.txt"
grep -h "^BAD" "$OUT"/*.log | awk '{print $2}' | sort | uniq -c | sort -rn > "$OUT/bad.txt"
echo DONE >> "$OUT/summary.txt"
