#!/usr/bin/env bash
#
# 手机上的 Hearth（Phone_Core）安装脚本 —— 在 Termux 里运行（docs/R05_PLAN.md W12.2，任务 15.1/0.2）。
#
# ⚠ 未在真机验证：R05 这一轮只写代码，不执行任何安装、启动与下载（docs/R05_PLAN.md 第 11 章）。
#   第一次真机运行请主人自己盯住每一步，脚本不代跑、不重试、不静默安装。
#
# 它只做四件事：
#   1) 检查 Termux 环境与 Node 版本（node:sqlite 要 Node ≥ 22.19，更早要 --experimental-sqlite）。
#   2) 试装 better-sqlite3（手机上没有 aarch64 预编译包，要现场编译）；装不上就写 HEARTH_SQLITE=node，
#      改用 Node 自带的 SQLite（适配层见 packages/store/src/sqlite.ts）。
#   3) 生成令牌签名密钥写 ~/.hearth/secret，权限 600；**已有密钥绝不覆盖**（换了密钥，家里存过的令牌就全认不出了）。
#   4) 签一个本机设备令牌，打印 App 能粘的配对地址 hearth://pair?host=…&port=…&token=…
#
# 脚本里没有任何真实密钥：密钥只在运行时生成，落在 ~/.hearth/secret（600）。

set -euo pipefail

# ---------------------------------------------------------------------------
# 路径与常量
# ---------------------------------------------------------------------------

HEARTH_HOME="${HEARTH_HOME:-$HOME/.hearth}"
# 解包后的发布目录（pack.sh 产出的 tar.gz 解开就是这个名字）
INSTALL_DIR="${HEARTH_INSTALL_DIR:-$HOME/hearth-phone}"
ENTRY="$INSTALL_DIR/dist/main.js"

ENV_FILE="$HEARTH_HOME/env"
SECRET_FILE="$HEARTH_HOME/secret"
CONFIG_DIR="$HEARTH_HOME/config"

# 回环端口：与 config/profiles/phone.yaml 的 server.port 一致，也可用环境变量改
PORT="${HEARTH_PORT:-8700}"

# node:sqlite 免 flag 的最低版本（Node 22.19 起才不要求 --experimental-sqlite）
NODE_OK_MAJOR=22
NODE_OK_MINOR=19
# 有 node:sqlite 但要 flag 的最低版本
NODE_FLAG_MINOR=5

say() { printf '%s\n' "$*"; }
die() { printf '不行：%s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------------------
# 0. 环境检查
# ---------------------------------------------------------------------------

[ -x "$(command -v pkg 2>/dev/null)" ] || die "没有 pkg 命令，这一步要在 Termux 里跑（不是电脑上的 shell）。"
command -v tar >/dev/null || die "没有 tar，解不开发布包。"

say "== 1/5 检查 Node =="

node_parts() {
  # 输出 "major minor"，取不到输出空串
  command -v node >/dev/null || return 0
  local v
  v="$(node -v 2>/dev/null | sed 's/^v//')"
  [ -n "$v" ] || return 0
  printf '%s %s' "${v%%.*}" "$(printf '%s' "$v" | cut -d. -f2)"
}

# Node 够不够新：返回 0 = 免 flag 可用，1 = 要加 --experimental-sqlite，2 = 太旧（或没装）
node_grade() {
  local parts major minor
  parts="$(node_parts)"
  [ -n "$parts" ] || return 2
  major="${parts%% *}"
  minor="${parts##* }"
  case "$major$minor" in
    '' | *[!0-9]*) return 2 ;;
  esac
  [ "$major" -gt "$NODE_OK_MAJOR" ] && return 0
  [ "$major" -eq "$NODE_OK_MAJOR" ] || return 2
  [ "$minor" -ge "$NODE_OK_MINOR" ] && return 0
  [ "$minor" -ge "$NODE_FLAG_MINOR" ] && return 1
  return 2
}

GRADE=0
node_grade || GRADE=$?
if [ "$GRADE" -eq 2 ]; then
  say "Node 太旧（$(node -v 2>/dev/null || echo 没有 node)），至少要 22.5 才有 node:sqlite。装 LTS："
  pkg install -y nodejs-lts
  GRADE=0
  node_grade || GRADE=$?
  [ "$GRADE" -ne 2 ] || die "装完还是太旧。Phone_Core 需要 Node ≥ 22.5（22.19 以上更好）。"
fi

case "$GRADE" in
  0) say "Node $(node -v)：自带 node:sqlite 可直接用。" ;;
  1)
    say "Node $(node -v)：有 node:sqlite，但要加 --experimental-sqlite，已写进 $ENV_FILE。"
    mkdir -p "$HEARTH_HOME"
    chmod 700 "$HEARTH_HOME"
    touch "$ENV_FILE"; chmod 600 "$ENV_FILE"
    grep -q '^NODE_OPTIONS=' "$ENV_FILE" || \
      printf 'NODE_OPTIONS="--experimental-sqlite"\n' >> "$ENV_FILE"
    ;;
  *) die "Node 版本不够（$(node -v 2>/dev/null || echo 无)）。" ;;
esac

[ -f "$ENTRY" ] || die "找不到 $ENTRY。先把发布包解到 $INSTALL_DIR，或设 HEARTH_INSTALL_DIR 指向解包目录。"

# ---------------------------------------------------------------------------
# 2. 后端：先试 better-sqlite3，装不上就换 node:sqlite
# ---------------------------------------------------------------------------

say "== 2/5 选 SQLite 后端 =="

mkdir -p "$HEARTH_HOME"
chmod 700 "$HEARTH_HOME"
touch "$ENV_FILE"
chmod 600 "$ENV_FILE"

try_better_sqlite3() {
  # 编译三件套缺任何一个都会失败，失败不算错误（有 node:sqlite 兜底）
  pkg install -y python make clang >/dev/null 2>&1 || true
  (cd "$INSTALL_DIR" && npm install --no-audit --no-fund --build-from-source better-sqlite3@11.8.1) \
    >/tmp/hearth-sqlite-build.log 2>&1
}

if try_better_sqlite3; then
  say "better-sqlite3 装好了（默认后端，行为与家里主机一致）。"
  # 之前写过 node 后端的话清掉，别留着误导
  sed -i '/^HEARTH_SQLITE=/d' "$ENV_FILE"
elif [ -d "$INSTALL_DIR/native/better-sqlite3" ] && \
     (cd "$INSTALL_DIR" && npm install --no-audit --no-fund --build-from-source ./native/better-sqlite3) \
       >/tmp/hearth-sqlite-build.log 2>&1; then
  say "从发布包里的源码编译成功了（native/better-sqlite3）。"
  sed -i '/^HEARTH_SQLITE=/d' "$ENV_FILE"
else
  say "better-sqlite3 编译失败（日志：/tmp/hearth-sqlite-build.log）。"
  say "改用 Node 自带的 SQLite：写 HEARTH_SQLITE=node 到 $ENV_FILE。"
  say "区别只有一处：内置 SQLite 若没编 FTS5，记忆全文索引会自动降级（检索本来就走 LIKE，功能不变）。"
  sed -i '/^HEARTH_SQLITE=/d' "$ENV_FILE"
  printf 'HEARTH_SQLITE=node\n' >> "$ENV_FILE"
fi

# ---------------------------------------------------------------------------
# 3. 密钥
# ---------------------------------------------------------------------------

say "== 3/5 令牌签名密钥 =="

if [ -s "$SECRET_FILE" ]; then
  say "已有密钥，保留不动（换密钥会让已签发的令牌全部失效）。"
else
  if command -v openssl >/dev/null; then
    umask 077
    openssl rand -hex 32 > "$SECRET_FILE"
  else
    # Termux 一般带 openssl；没有就用内核随机源，效果等价（32 字节）
    umask 077
    head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$SECRET_FILE"
    printf '\n' >> "$SECRET_FILE"
  fi
  say "已生成新密钥。"
fi
chmod 600 "$SECRET_FILE"
# 600 是硬要求：服务端启动时也会复查（packages/gateway 的 secret guard），组可读就直接拒绝启动
[ "$(stat -c '%a' "$SECRET_FILE")" = "600" ] || die "$SECRET_FILE 权限不是 600，请检查文件系统。"

grep -q '^HEARTH_SECRET_FILE=' "$ENV_FILE" || \
  printf 'HEARTH_SECRET_FILE=%s\n' "$SECRET_FILE" >> "$ENV_FILE"

# ---------------------------------------------------------------------------
# 4. 配置
# ---------------------------------------------------------------------------

say "== 4/5 配置档 =="

mkdir -p "$CONFIG_DIR/profiles" "$INSTALL_DIR/data"
# phone.yaml 是随包发的配置档；放到 ~/.hearth/config 下，数据目录就在手机上
cp -f "$INSTALL_DIR/config/profiles/phone.yaml" "$CONFIG_DIR/profiles/phone.yaml"
[ -f "$CONFIG_DIR/hearth.yaml" ] || cp -f "$INSTALL_DIR/config/hearth.yaml" "$CONFIG_DIR/hearth.yaml"
[ -f "$CONFIG_DIR/models.yaml" ] || cp -f "$INSTALL_DIR/config/models.yaml" "$CONFIG_DIR/models.yaml" 2>/dev/null || \
  say "没有 models.yaml：模型来源会用默认配置，之后可在 App 里设。"
grep -q '^HEARTH_CONFIG_DIR=' "$ENV_FILE" || \
  printf 'HEARTH_CONFIG_DIR=%s\n' "$CONFIG_DIR" >> "$ENV_FILE"
grep -q '^HEARTH_PORT=' "$ENV_FILE" || printf 'HEARTH_PORT=%s\n' "$PORT" >> "$ENV_FILE"

say "配置在 $CONFIG_DIR（密钥一律写引用 env:NAME，不要把密钥本身写进 yaml）。"

# ---------------------------------------------------------------------------
# 5. 本机配对令牌
# ---------------------------------------------------------------------------

say "== 5/5 本机配对地址 =="

export HEARTH_CONFIG_DIR="$CONFIG_DIR"
# shellcheck disable=SC1090
if [ -r "$ENV_FILE" ]; then . "$ENV_FILE"; fi
export HEARTH_SECRET="$(cat "$SECRET_FILE")"

issue_out="$(node "$ENTRY" token issue-device --label "本机 Termux" \
  --url "http://127.0.0.1:$PORT" --profile phone 2>&1)" || {
  say "签发令牌失败，先起服务再手动执行："
  say "  node $ENTRY token issue-device --label 本机 --url http://127.0.0.1:$PORT --profile phone"
  printf '%s\n' "$issue_out"
  exit 0
}

# CLI 打印的是 hearth://pair?url=…&token=…；App 的「本机」输入框认 host/port/token 三个键，
# 这里按 App 的格式再输出一遍（两种格式 App 都收，见 TermuxLogic.kt 的 PairLink）。
token="$(printf '%s\n' "$issue_out" | sed -n 's/.*token=\([A-Za-z0-9_-]\{20,\}\).*/\1/p' | tail -1)"
if [ -z "$token" ]; then
  say "没从输出里认出令牌，原样贴在这里，主人在 App 里手输："
  printf '%s\n' "$issue_out"
else
  say ''
  say '把下面这行粘进 App 的「手机上的 Hearth → 配对地址」：'
  printf 'hearth://pair?host=127.0.0.1&port=%s&token=%s\n' "$PORT" "$token"
  say ''
  say '令牌只显示这一次，App 存进本机加密区后就不再出现。'
fi

say ''
say '下一步：sh scripts/phone/hearth-phone start    （或直接在 App 里点「启动手机上的 Hearth」）'
say '开机自启：cp scripts/phone/boot/hearth-phone.sh ~/.termux/boot/ && chmod +x ~/.termux/boot/hearth-phone.sh'
