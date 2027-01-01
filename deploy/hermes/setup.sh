#!/usr/bin/env bash
# 为 Hearth 准备独立的 Hermes profile（~/.hermes/profiles/hearth），不修改默认 profile。
#
# 使用 Hermes 官方的 profile 机制，好处是：
#   - 配置、记忆、会话与默认 profile 完全隔离；
#   - Hermes 为它生成独立的服务名（hermes-gateway-hearth），不会改写默认网关的 systemd 单元。
#
# 用法：
#   hermes profile create hearth --no-skills --no-alias   # 首次
#   pnpm hearthd token issue-engine --engine hermes        # 把输出的 hth_ 令牌存入下面的 TOKEN_FILE
#   deploy/hermes/setup.sh
#   hermes --profile hearth gateway run                   # 前台运行（或 gateway install 安装为服务）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PROFILE="${HERMES_PROFILE:-hearth}"
PROFILE_DIR="${HOME}/.hermes/profiles/${PROFILE}"
TOKEN_FILE="${TOKEN_FILE:-$ROOT/.hermes-hearth/engine.token}"
HEARTH_URL="${HEARTH_URL:-http://127.0.0.1:8700}"

[[ -d "$PROFILE_DIR" ]] || { echo "Hermes profile 不存在：$PROFILE_DIR（先运行 hermes profile create $PROFILE --no-skills --no-alias）" >&2; exit 1; }
[[ -s "$TOKEN_FILE" ]] || { echo "缺少引擎令牌：$TOKEN_FILE" >&2; exit 1; }
grep -q '^HERMES_API_KEY=' "$ROOT/.env" 2>/dev/null || { echo "缺少 .env 中的 HERMES_API_KEY" >&2; exit 1; }

umask 077
ENGINE_TOKEN="$(tr -d '\n' < "$TOKEN_FILE")"
API_KEY="$(grep '^HERMES_API_KEY=' "$ROOT/.env" | cut -d= -f2-)"

[[ -f "$PROFILE_DIR/config.yaml" ]] && cp "$PROFILE_DIR/config.yaml" "$PROFILE_DIR/config.yaml.bak.$(date +%Y%m%d%H%M%S)"
sed -e "s#\${HEARTH_URL}#${HEARTH_URL}#g" -e "s#\${ENGINE_TOKEN}#${ENGINE_TOKEN}#g" \
  "$ROOT/deploy/hermes/config.yaml.tmpl" > "$PROFILE_DIR/config.yaml"

# 只写这一个 profile 的 .env：API Server 只监听本机且必须带密钥；不放任何云端 API Key
cat > "$PROFILE_DIR/.env" <<EOF
API_SERVER_ENABLED=true
API_SERVER_HOST=127.0.0.1
API_SERVER_PORT=8642
API_SERVER_KEY=${API_KEY}
API_SERVER_MODEL_NAME=hermes-agent
EOF
chmod 600 "$PROFILE_DIR/config.yaml" "$PROFILE_DIR/.env"

echo "已写入 $PROFILE_DIR/config.yaml 与 .env"
echo "前台运行：hermes --profile $PROFILE gateway run"
