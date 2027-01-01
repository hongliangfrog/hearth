# 开发规范

## 环境

- Node.js 22 LTS（见 `.nvmrc`），pnpm 9（见 `package.json` 的 `packageManager`）
- 编辑器按 `.editorconfig` 设置：UTF-8、LF、两空格缩进

```bash
pnpm install
pnpm check        # 类型检查 + ESLint + Prettier 检查
pnpm dev          # 启动服务（tsx 直接运行 TypeScript，不需要先构建）
pnpm build        # 构建 apps/hearthd/dist
```

## 模块边界

依赖方向只能自上而下，禁止反向依赖或循环依赖：

```text
apps/hearthd
   └─ gateway
        ├─ engine ─────────────┐
        ├─ mcp-server ─┬─ policy
        │              └─ privacy
        ├─ model-gateway ─ privacy
        ├─ notify
        └─ store
             └─ core（所有包都可以依赖）
```

| 包            | 职责                                 | 不能做的事                                                    |
| ------------- | ------------------------------------ | ------------------------------------------------------------- |
| core          | 配置、错误、日志、时区、ID、密钥引用 | 不依赖任何其他 workspace 包                                   |
| store         | SQL 迁移与 Repository                | 不包含业务规则；不做 HTTP                                     |
| privacy       | 敏感检测与打码                       | 纯函数，不做 I/O                                              |
| policy        | 授权决策                             | 纯函数，不做 I/O；不直接读数据库（授权规则通过接口注入）      |
| model-gateway | 模型路由、调度、转发、审计           | 不理解工具、会话等业务概念                                    |
| mcp-server    | 工具定义与执行管线                   | 工具内部不做授权判断，统一交给 PolicyEngine                   |
| engine        | 引擎适配                             | 不读写数据库                                                  |
| gateway       | HTTP 接口、对话服务、调度            | 路由处理函数只做参数校验和调用，业务逻辑放进服务或 Repository |

组装（依赖注入）只在 `apps/hearthd/src/bootstrap.ts` 中进行。

## 编码约定

- TypeScript `strict`，禁止 `any`；外部输入（HTTP 请求体、模型给的工具参数、配置文件）一律用 Zod 校验。
- 错误统一抛 `HearthError(code, message, status)`：`code` 是稳定的机器可读错误码（snake_case），`message` 是面向用户的中文说明，不包含内部细节。
- 时间在数据库和接口中一律使用 UTC ISO 8601；与用户交互时按家庭时区换算（`@hearth/core` 的 time 工具）。
- 日志用 pino 结构化输出，**不得记录对话内容、令牌和密钥**。
- 审计的 `detail` 只放元数据，不放内容。
- SQL 一律使用参数绑定，禁止拼接用户输入。
- 数据库迁移只追加，不修改已发布的迁移。

## 新增一个工具

1. 在 `packages/mcp-server/src/tools/` 中用 `defineTool` 定义：
   - `description` 写清楚**什么时候**调用，而不只是它能做什么，因为模型靠它来决定何时调用；
   - 如实声明 `risk`（read / write / destructive / external）、`external`、`reversible`，授权决策依赖这些字段；
   - `risk` 不是 read 的工具要提供 `preview`，让用户不看参数也能明白要确认的是什么；
   - 返回个人数据的工具，在文本开头加 `PRIVATE_DATA_MARKER`。
2. 在 `tools/index.ts` 中注册。
3. 需要新表时，在 `packages/store/src/migrations.ts` 追加迁移，并新增 Repository。
4. 在 `evals/smoke.yaml` 中增加用例。
5. 如果需要在手机或网页上直接操作，更新 `contracts/openapi/hearth-v1.yaml` 和 `routes/api.ts`。

## 新增一个模型来源

只改配置，不用写代码：在 `config/models.yaml` 的 `providers` 中添加，声明正确的 `zone`，再把模型加进 `aliases` 的 `prefer` 列表。

## 修改隐私规则

`packages/privacy/src/rules.ts` 与 `contracts/privacy/rules.json` 必须同步修改，安卓端使用后者。修改后要跑一遍 `evals/smoke.yaml` 中的隐私用例。

## 提交

- 提交信息使用约定式格式：`feat(mcp): 新增 reminder_snooze 工具`、`fix(gateway): ...`；
- 依赖升级单独提交，先跑冒烟用例；
- 密钥、`config/hearth.yaml`、`config/models.yaml`、`data/` 不进仓库（见 `.gitignore`）。
