# 手机上运行 DeepSeek Harness

> **状态：实验性（2026-10-06）**。App 内置的「手机直连云端」（DeviceAgent，docs/AGENT_RUNTIMES.md 第 4 章）
> 已转正为主力的手机端智能体路径（C 系列，docs/shengji/UPGRADE_REQUIREMENTS.md §4），覆盖了与本章重叠的能力且免 Termux。
> 本章方案与 App 内直连并行可用，但不再投入新功能；待端侧模型（D 系列）成熟后评估删除。
>
> 相关：[AGENT_RUNTIMES.md](AGENT_RUNTIMES.md)（三种运行位置）、[STATUS.md](STATUS.md)

## 1. 为什么要借助 Termux

DeepSeek Harness（dsh）是 Node.js 程序，要求 Node ≥ 22.19。安卓 App 里可嵌入的 Node 运行时（nodejs-mobile）目前停留在更早的版本，而且 dsh 还依赖原生模块与子进程，所以**没法直接打包进 App**。

可行、也最省事的做法：在同一台手机的 **Termux**（手机上的 Linux 环境，提供最新的 Node.js）里运行 dsh，App 通过手机本机回环地址与它通信。流量不出手机，只有模型请求发往你配置的云端 API。

```text
Hearth App ──127.0.0.1:8765（配对密钥）──► hearth-phone-dsh（桥） ──stdio JSON-RPC──► dsh --profile sdk
                                                                                   ├─ 模型：云端 API（DeepSeek 官方等）
                                                                                   └─ 工具：家里 Hearth 的 MCP（主人授权范围内）
```

App 内置的“手机直连云端”是一个轻量循环；手机上的 DeepSeek Harness 是完整的智能体：多步规划、子智能体、上下文压缩、联网搜索、失败重试，适合复杂任务。

## 2. 组成

| 部分                  | 位置                                     | 作用                                                                |
| --------------------- | ---------------------------------------- | ------------------------------------------------------------------- |
| 桥 `hearth-phone-dsh` | `apps/phone-dsh`                         | 启动并常驻 dsh；在 127.0.0.1 提供 `/health`、`/turn`（SSE）         |
| 手机 overlay          | `apps/phone-dsh/hearth-phone.patch.yml`  | 管家人设；关闭文件、终端工具；接入家里 Hearth 的 MCP                |
| 设备专用 MCP 令牌     | Hearth `POST /api/v1/agent/engine-token` | 作用域 `mcp + device`：MCP 只暴露授权范围内的工具，不能用家里的模型 |
| App 客户端            | `core/data/agent/PhoneHarness.kt`        | 配对、状态检查、发起对话、把完成的一轮记到家里的会话                |
| App 设置页            | `feature/butler/PhoneHarnessScreen.kt`   | 安装说明、生成配置命令、配对                                        |

## 3. 安全边界

- **本机回环 + 配对密钥**：桥只监听 127.0.0.1，并校验密钥（常量时间比较），同一台手机上的其他 App 无法调用。
- **家庭工具范围**：由主人在“手机直连云端”设置的范围决定（默认不允许），家里的 Hearth 在 MCP 层强制执行；同一台设备重新签发令牌时，旧令牌自动吊销。
- **云端 API Key 只在 Termux 里**：App 生成的配置命令里是占位符，Key 由用户在 Termux 中填写，保存在 `~/.hearth-phone/config.json`（权限 600），不经过 App、不上传到家里。
- **出网可见**：每一轮都记录到家里的会话与出网审计（`llm.device_agent`，provider `phone-dsh`）。

## 4. 使用步骤

1. 从 F-Droid 安装 Termux。
2. Termux 中：`pkg install -y nodejs-lts && npm i -g @deepseek-ai/dsh@next @hearth/phone-dsh`
3. App：设置 → 手机上的 DeepSeek Harness → 生成配置命令，替换 DeepSeek Key 后在 Termux 执行。
4. Termux 中运行 `hearth-phone-dsh`，把显示的配对密钥粘贴回 App。
5. 对话页右上角菜单 → “手机上的 DeepSeek Harness”。

`@hearth/phone-dsh` 尚未发布到 npm；发布前可以把本仓库拷到手机上，在 `apps/phone-dsh` 目录执行 `npm start`。

## 5. 限制

- 需要 Termux 常驻：国产手机要把 Termux 加入电池白名单，并在 Termux 通知栏开启 wakelock。
- dsh 协议没有单轮取消：停止生成时桥会重启 dsh 子进程（约一两秒）。
- 家里连不上时，dsh 仍可对话，但看不到家里的数据（overlay 中的人设会让它如实说明）。
