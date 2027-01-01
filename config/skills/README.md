# 技能（Skills）

技能用来扩展管家的能力。在这个目录下放一个 `<id>.yaml`，管家在 1 秒内自动接入，不用重启。

- 接入后，技能里的工具以 `skill_<id>__<工具名>` 的名字出现在 Hearth MCP 里，DeepSeek Harness 和内置引擎都能调用。
- 每次调用都会经过 Hearth 的工具管线，依次是：参数校验、幂等、来源降权、授权与放手档位、审计。
- 有副作用的工具必须在 `tools:` 里声明效果。没有声明的，一律按"对外发出、需要你确认"处理。

| 效果 | 含义 | 默认授权 |
| --- | --- | --- |
| read | 只读 | 直接执行 |
| local | 只改家里的数据 | 直接执行（可撤销） |
| external / others | 对外发出、影响他人 | 需要你确认 |
| money | 涉及钱 | 由你本人完成 |
| irreversible | 不可撤销 | 需要你确认 |

凭据写在 `secrets:` 里，只写名字。值从环境变量读取（写在 `.env` 里），只注入技能进程，不会进入提示词、日志或审计。

示例文件以 `.example.yaml` 结尾，不会被加载。要启用哪个，就复制一份并去掉 `.example`。

```bash
hearthd skills list          # 已接入的技能与工具
hearthd skills test email    # 自检
hearthd skills disable email # 停用（不删配置，1 分钟内生效）
```
