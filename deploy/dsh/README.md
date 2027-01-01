# 接入 DeepSeek Harness

设计见 [docs/AGENT_RUNTIMES.md](../../docs/AGENT_RUNTIMES.md) 第 3 章。

## 1. 获取 dsh

二选一：

- **npm 发布版**：`npm i -g @deepseek-ai/dsh@next`
- **源码（含 Hearth 插件）**：`vendor/deepseek-harness`（上游 MIT 仓库的本地副本，另加 `packages/extensions/hearth`）

  ```bash
  cd vendor/deepseek-harness
  pnpm install
  pnpm run build          # 首次完整构建较慢，之后按需增量
  node apps/cli/lib/bin.js --version
  ```

  用源码时，把 `config/hearth.yaml` 中 `engines.providers.dsh.command` 设为 `node`，`args` 改为 `['<绝对路径>/apps/cli/lib/bin.js', '--profile', 'sdk', '--patch', '../deploy/dsh/hearth.patch.yml']`，并去掉 `profile`（或保留 `profile: sdk` 并把 bin 路径作为 command）。

发布版不包含 `@deepseek-ai/dsh-hearth` 插件：在 profile 目录执行 `dsh plugin --profile sdk add <本仓库>/vendor/deepseek-harness/packages/extensions/hearth`，或只使用 MCP（删掉 overlay 里的 `hearth` 行，情境快照由 Hearth 在每轮输入中附带）。

## 2. 签发令牌并配置

```bash
pnpm hearthd token issue-engine --engine dsh      # 输出 hth_…
# .env
HEARTH_DSH_ENGINE_TOKEN=hth_…
DEEPSEEK_API_KEY=sk-…                             # provider 为 deepseek-official 时
```

`config/hearth.yaml`：取消 `engines.providers.dsh` 的注释（见 `config/hearth.example.yaml`），需要时设置 `tasks.engine: dsh`。

## 3. 数据不出家门（可选）

在 `$DSH_HOME/profiles/sdk/cordis.patch.yml` 为 `dsh-llm-pi-ai` 增加一个指向 Hearth 模型网关的 provider：

```yaml
- id: llm-pi-ai
  config:
    providers:
      hearth:
        displayName: Hearth
        api: openai-completions
        baseURL: http://127.0.0.1:8700/llm/v1
        apiKeyEnv: HEARTH_ENGINE_TOKEN
        models:
          - id: hearth-auto
            contextWindow: 65536
```

然后在 `config/hearth.yaml` 中设置 `provider: hearth`、`model: hearth-auto`。此时模型请求经过 Hearth 的隐私路由（含个人信息的只走家里的模型）。

## 4. 验证

```bash
pnpm hearthd doctor        # dsh 握手、模型路由、MCP 配置检查
```
