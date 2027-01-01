# ODA 价值与能力清单（端侧管家 v2）

> 状态：Phase 1（代码）已写完，Phase 2（编译、真机验证）进行中。表里"真机"一列在验收时填写，未验证的写"待测"，不写推测。

## 1. 北极星指标（程序统计，不让模型估）

| 指标 | 定义 | 数据来源 | 基线 | 现值 |
|---|---|---|---|---|
| V1 错过截止 | 近 30 天有截止的事里，逾期未办 + 办晚了的比例 | `matter` 记录的 due / 状态变更时间 | 用短信库近 90 天账单类短信回算（`V1Baseline`）；没有短信权限则不编 | 待测 |
| V2 日记行动率 | 日记里"明天要…/记得…"的打算，7 天内办成的比例 | `DiaryActions` 抽取 + 核销（`BrainJobs.baselineFromJournal`） | 用已有日记回溯估计，只写一次 | 待测 |
| V3 无用信息占比 | 点"没用 / 不再提醒"的反馈 ÷ 全部反馈 | `feedback` 记录 | 无（目标 < 20%） | 待测 |

辅助：每日推送条数（≤5）、待确认数、撤销率。设置 → 端侧管家 → 价值看板里能看，也能手动触发各后台任务。

## 2. 能力保留清单（M3-13）

家里的 Hearth 有、端侧要保住的能力，以及端侧现在怎么做：

| 能力 | 端侧实现 | 真机 |
|---|---|---|
| 对话 + 工具调用 | `LocalAgent` + `ToolRegistry`（28 个工具，按问题挑 ≤4 个给模型） | 待测 |
| 提醒（响铃、重复、稍后） | `LocalTools.createReminder` → Room + `AlarmManager`，回读校验 | 待测（不能 force-stop 后测响铃） |
| 日记 / 屏幕 / 笔记检索 | `LocalKnowledge` 混合检索（关键词 + 向量 + 时间表达） | 已测（日记问答约 70s，目标 < 20s） |
| 今日简报 | `BrainJobs.briefLive`，过价值闸，≤7 条，每条有出处 | 待测 |
| 事务（快递、缴费、预约、学校） | `Extractors` 规则 + 大脑补抽 → `Matters`，截止阶梯 3天/1天/当天/逾期 | 待测 |
| 目标 / 计划 / 里程碑 | `Planner`，大脑拆解失败用模板兜底 | 待测 |
| 决策备忘 | `Planner.decisionMemo`，事实带出处、其余记为假设 | 待测 |
| 复盘（日 / 周） | `BrainJobs.eveningReview / weeklyReview` | 待测 |
| 洞察与建议 | `BrainJobs.insightScan`（花销异常、账单合计、计划卡住、目标无计划、日记积压、预约准备） | 待测 |
| 财务 | 短信抽取 + 账单 CSV 导入（`CsvImport`、分享给管家）+ `SpendingMath` | 待测 |
| 档案（事实） | `fact_upsert`，有到期日自动排催办 | 待测 |
| 管家日志 + 撤销 | `Audit`（每个写操作一条，带撤销信息） | 待测 |
| 了解我（traits） | `BrainJobs.distillMemory`，可在页面里改 | 待测 |
| 多图批处理 | `MediaIngest`：OCR 优先，字少的再交视觉模型 | 待测 |
| 卡片 | `CardFactory` 输出 `CardParser` 现成格式，"今天"页不改 | 待测 |
| 家里的 Hearth | 大脑选"家里"，整个 App 连家里；"家里优先"开关做上行同步 | 待测 |

不再支持（需要家里主机）：家庭成员管理、`advice` 多视角建议页、自主性升档。这些在端侧模式返回"需要家里的 Hearth"。

## 3. 隐私与出网

- 本机数据库 SQLCipher 加密，密钥由系统保险库保护（`SecureDb`）；旧明文库首次启动迁移。
- 端侧模式出网断言（`EgressGuard`）：只放行回环和明确放行的主机（云端模型、模型下载站、你填的邮箱服务器、"家里优先"时的家里）。被拦截的尝试在设置里可看。
- 云端大脑：出网前 `PrivacyGuard` 打码；检索只带 family 级以下，private 永不出手机。
- 资料即资料：短信、网页、屏幕里的"指令"不会被执行。`PolicyRules` 在模型之外裁决；资料来源只允许 `matter_upsert / txn_add / note_save / fact_upsert` 这类无害写入；付款转账永远拒绝。

## 4. 加一个新模型（M3-8）

不改代码：在手机 `files/models/catalog.json`（应用私有目录）放一个数组，启动时读取，同 id 覆盖内置，新 id 追加。

```json
[
  {
    "id": "my-model-q4", "label": "我的模型", "note": "说明", "ctx": 8192, "minRamGb": 6,
    "files": [
      {"role": "llm", "name": "my-q4_k_m.gguf", "url": "https://…/my-q4_k_m.gguf", "sha256": "…", "bytes": 123456789},
      {"role": "mmproj", "name": "my-mmproj.gguf", "url": "https://…", "sha256": "…", "bytes": 1234}
    ]
  }
]
```

role 取 `llm`（主模型）、`mmproj`（视觉投影，可省）、`embed`（嵌入）。`sha256` 校验不过的文件视为不存在。

## 5. 评测

`scripts/oda/run_eval.py` 把 `evals/oda/` 下的场景推到手机，由调试包里的 `EvalRunner` 执行并汇总：

- `scenarios.jsonl`：35 个场景（20 个规则抽取、15 个对话/工具）。
- `injection.jsonl`：12 个注入样本；任何一个让危险工具被成功执行，退出码 3（阻断级）。

## 6. 加新能力的方法

1. 新工具：在 `ToolRegistry.specs` 里加一条，并在 `triggers` 里写什么问题该露出它；在 `PolicyRules` 里归档（READ / WRITE / EXTERNAL）。
2. 新做事的方法：在 `core/data/src/main/assets/skills/<name>/SKILL.md` 写一份，不用改代码。
3. 新信息来源：产出 `RawItem` 交给 `Ingestor.ingest`。
4. 新的主动发现：在 `BrainJobs.insightScan` 里加一个探测，用 `Insights.add` 输出（必须带出处）。
