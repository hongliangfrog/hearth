#!/usr/bin/env bash
# 通过 Hearth /api/v1 与默认引擎对话（开发调试用）。
# 用法：scripts/chat.sh "消息"            新建会话
#       CONV=<会话ID> scripts/chat.sh "消息"   继续会话
# 设备令牌默认读取 .hermes-hearth/device.token，或用环境变量 HEARTH_TOKEN 指定。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
URL="${HEARTH_URL:-http://127.0.0.1:8700}"
TOKEN="${HEARTH_TOKEN:-$(tr -d '\n' < "$ROOT/.hermes-hearth/device.token")}"
MSG="${1:?用法：scripts/chat.sh \"消息\"}"

if [[ -z "${CONV:-}" ]]; then
  CONV="$(curl -sf "$URL/api/v1/conversations" -H "Authorization: Bearer $TOKEN" \
    -H 'content-type: application/json' -d '{}' | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')"
  echo "会话：$CONV" >&2
fi

BODY="$(python3 -c 'import json,sys;print(json.dumps({"content":sys.argv[1]}))' "$MSG")"
curl -sN -m "${TIMEOUT:-600}" "$URL/api/v1/conversations/$CONV/messages" \
  -H "Authorization: Bearer $TOKEN" -H 'content-type: application/json' -d "$BODY" |
  python3 -u -c '
import json, sys
event = None
for line in sys.stdin:
    line = line.rstrip("\n")
    if line.startswith("event: "):
        event = line[7:]
    elif line.startswith("data: "):
        d = json.loads(line[6:])
        if event == "text":
            print(d["delta"], end="", flush=True)
        elif event == "tool_call":
            print(f"\n[调用工具 {d['"'"'name'"'"']}]", flush=True)
        elif event == "error":
            print(f"\n[错误 {d['"'"'code'"'"']}] {d['"'"'message'"'"']}", flush=True)
        elif event == "done":
            print(flush=True)
'
