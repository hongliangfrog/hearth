# 运维手册

> 适用：家庭主机上的 Hearth + 手机 App。部署细节见 [deploy/](../deploy/)，安全模型见 [SECURITY.md](SECURITY.md)。

## 1. 首次部署（约 30 分钟）

1. 主机装 Node.js 22、pnpm 9，克隆仓库，`pnpm install`。
2. `cp .env.example .env`，填 `HEARTH_SECRET`（`openssl rand -base64 48`）和 `QWEN_API_KEY`。
3. `cp config/hearth.example.yaml config/hearth.yaml`、`cp config/models.example.yaml config/models.yaml`、`cp config/goals.example.yaml config/goals.yaml`，按家里情况改家庭名、时区、目标。
4. 启动：`set -a; . ./.env; set +a; pnpm hearthd serve`（长期运行用 `deploy/hearth.service`）。
5. `pnpm hearthd doctor`：模型来源、引擎全部通过。
6. 远程访问：推荐 Tailscale + Caddy（`deploy/Caddyfile`），手机在外面也能连。
7. `pnpm hearthd token issue-device --label 我的手机`，手机安装 App 后填地址与令牌。
8. 家人：在 App“设置 → 家庭成员”添加并生成邀请码，家人的手机配对时填邀请码。

## 2. 日常

| 事项   | 做法                                                                        |
| ------ | --------------------------------------------------------------------------- |
| 看状态 | App“设置”看模型与引擎；主机上 `pnpm hearthd doctor`                         |
| 备份   | 默认每天 03:30 自动备份到 `data/backups`，保留 7 份；建议把该目录同步到 NAS |
| 恢复   | 停服务 → 把备份文件复制为 `data/hearth.db`（删除 `-wal`、`-shm`）→ 启动     |
| 升级   | `git pull && pnpm install && pnpm check`，重启服务；数据库迁移自动执行      |
| 看出网 | App“设置 → 出网记录”：每次发到云端模型的请求都有记录                        |

## 3. 常见操作

- **换模型**：改 `config/models.yaml` 的 `name` 或新增模型、调整 `aliases.prefer` 顺序，重启。不想让云端处理家庭数据：删掉来源上的 `allowPrivate: true`。
- **手机丢了**：主机上 `pnpm hearthd token list` 找到该设备，`pnpm hearthd token revoke <id>`。
- **密钥泄露**：更换 `HEARTH_SECRET` 后所有令牌失效，所有设备需要重新配对；更换 `QWEN_API_KEY` 只需重启。
- **推送收不到**：App 需要通知权限；国产手机需在系统设置里允许 Hearth 自启动、后台运行、忽略电池优化。

## 4. 发布安卓版

```bash
export HEARTH_KEYSTORE=/secure/hearth-release.jks
export HEARTH_KEYSTORE_PASSWORD=…   # 不要写进仓库
export HEARTH_VERSION_CODE=12 HEARTH_VERSION_NAME=0.2.0
cd apps/android && ./gradlew :app:assembleRelease
```

生成 `app/build/outputs/apk/release/app-release.apk`，分发给家人安装。

## 5. 隐私说明（给家人看）

- 数据存在家里的主机上，不存在任何第三方服务器。
- 对话、记忆、账目会交给配置的模型处理（当前为阿里云百炼千问）；验证码、密码、完整证件号、银行卡号在发出前打码或根本不采集。
- 每个人的记忆、提醒、账目只有自己能看到；标为“家庭共享”的记忆全家可见。
- 管家做的每件事都在“管家日志”里，可以撤销；付款、签约、对外发消息永远由本人完成。
