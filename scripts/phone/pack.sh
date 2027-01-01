#!/usr/bin/env bash
#
# 打开发布包：dist/hearth-phone-<版本>.tar.gz（docs/R05_PLAN.md W12.2，任务 15.1）。
#
# ⚠ 未在真机验证：这个脚本只在电脑上跑；跑之前必须先过 `pnpm check`（R05 这一轮没跑过，见 docs/rounds/R05.md）。
#
# 包里放什么（手机上不能再 pnpm install，所以第三方依赖要带全）：
#   dist/main.js      预构建的服务端（@hearth/* 全部打进去了，第三方保持 external）
#   node_modules/     第三方运行时依赖（pnpm deploy 出来的生产依赖）
#   config/           hearth.yaml、models.yaml、profiles/、playbooks/、skills/
#   scripts/phone/    安装、启停、开机自启三个脚本
#   native/           better-sqlite3 的源码（Termux 上要现场编译；编译失败就走 node:sqlite）
#   VERSION           版本号，hearth-phone status 会读它
#
# 包里**不放**：.env、~/.hearth 下的任何密钥、data/（家庭数据）、debug.keystore、.hermes-hearth/。
# 密钥由 phone-install.sh 在手机上现生成，绝不随包分发。
#
# dsh（DeepSeek Harness）默认不打包：vendor/deepseek-harness 体积大且要单独构建，
# 需要就加 --with-dsh（先 cd vendor/deepseek-harness && pnpm install && pnpm run build）。

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

VERSION="$(node -p "require('./package.json').version")"
STAGE="dist/phone-stage/hearth-phone"
TARBALL="dist/hearth-phone-${VERSION}.tar.gz"
WITH_DSH=0

for arg in "$@"; do
  case "$arg" in
    --with-dsh) WITH_DSH=1 ;;
    *) printf '不认识的选项：%s（可用：--with-dsh）\n' "$arg" >&2; exit 1 ;;
  esac
done

say() { printf '%s\n' "$*"; }
die() { printf '不行：%s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------------------
# 1. 构建产物
# ---------------------------------------------------------------------------

[ -f apps/hearthd/dist/main.js ] || die "没有 apps/hearthd/dist/main.js，先跑 pnpm build。"
[ -d config/profiles ] || die "没有 config/profiles，配置文件不在仓库里？"

# 只带密钥引用的配置文件才允许入包：hearth.yaml / models.yaml 里写的是 env:NAME，不是值本身。
if grep -rEn '^[[:space:]]*(apiKey|token|secret)[[:space:]]*:[[:space:]]*[^e]' config/hearth.yaml config/models.yaml 2>/dev/null | grep -v 'env:' >/dev/null; then
  die "config 里有看起来像明文密钥的行（应为 env:NAME 引用），先改回去再打包。"
fi

# ---------------------------------------------------------------------------
# 2. 铺目录（STAGE 由本脚本自己生成，重跑先清掉）
# ---------------------------------------------------------------------------

rm -rf "dist/phone-stage"
mkdir -p "$STAGE"

say "== 复制发布内容 =="
mkdir -p "$STAGE/dist" "$STAGE/config" "$STAGE/scripts/phone" "$STAGE/native"
cp -r apps/hearthd/dist/. "$STAGE/dist/"
cp -r config/. "$STAGE/config/"
cp -r scripts/phone/. "$STAGE/scripts/phone/"
printf '%s\n' "$VERSION" > "$STAGE/VERSION"
cp package.json "$STAGE/package.info.json" # 只留个凭据，不参与运行

# 第三方运行时依赖：pnpm deploy 会按 workspace 关系算出生产依赖树
# 注意：不要加 `--legacy`，那是 pnpm 10 的旗（本仓用 pnpm 9.15.4，不认会直接报错退出）
if [ -d node_modules/.pnpm ]; then
  pnpm --filter=@hearth/hearthd deploy --prod "dist/phone-stage/deploy" >/dev/null
  DEPLOY_MODULES="dist/phone-stage/deploy/node_modules"
  [ -d "$DEPLOY_MODULES" ] || die "pnpm deploy 没产出 node_modules。"
  cp -r "$DEPLOY_MODULES" "$STAGE/node_modules"
  # 原生模块只带源码，不带这台机器的 .node 二进制（手机上架构不同，必须重编）
  rm -rf "$STAGE/node_modules/better-sqlite3/build"
  for src in node_modules/.pnpm/better-sqlite3@*/node_modules/better-sqlite3; do
    if [ -d "$src" ]; then
      cp -r "$src" "$STAGE/native/"
      break
    fi
  done
else
  die "没有 node_modules/.pnpm，先 pnpm install --frozen-lockfile。"
fi

if [ "$WITH_DSH" -eq 1 ]; then
  [ -d vendor/deepseek-harness/apps/cli/lib ] || die "vendor/deepseek-harness 还没构建。"
  mkdir -p "$STAGE/vendor"
  cp -r vendor/deepseek-harness "$STAGE/vendor/deepseek-harness"
  say "已带上 dsh（记得在 phone.yaml 里把 engines.providers.dsh.command 指到它）。"
fi

# 任何家庭数据与密钥都不该出现在上面这些目录里，最后再排一次
# （写成 if 而不是 `… && die`：find|grep 没找到时返回非 0，set -e 会把正常流程打断）
if find "$STAGE" \( -name '*.db' -o -name '*.db-wal' -o -name '.env' -o -name '*.keystore' -o -name '*.token' \) | grep -q .; then
  die "发布目录里出现了数据文件或密钥文件，删掉再打包。"
fi

# ---------------------------------------------------------------------------
# 3. 打包
# ---------------------------------------------------------------------------

chmod +x "$STAGE/scripts/phone/hearth-phone" "$STAGE/scripts/phone/phone-install.sh" \
  "$STAGE/scripts/phone/boot/hearth-phone.sh"

tar czf "$TARBALL" -C dist/phone-stage hearth-phone
rm -rf dist/phone-stage

say "已生成 $TARBALL"
say '传到手机：在 Termux 里 curl -fLO <地址>，tar xzf 解开后会得到 hearth-phone/ 目录。'
say '就在该目录里跑 sh scripts/phone/phone-install.sh（它默认按 ~/hearth-phone 找，改位置就设 HEARTH_INSTALL_DIR）。'
