# R07 LLM 评委（judge）评分规范

> 计划依据：`docs/R07_POLISH_PLAN.md` §5.3。本文件是评委提示词与打分契约的唯一来源。
> 评委只对 **25_cards / 26_advice / 21_multi_step** 三族开启（§3.3「judge（可选，花钱）」），
> 逐条对录制（`--record`）后的真实模型输出打分；离线回放没有真实输出，不打分。

## 1. 评委模型

- 别名：**`hearth-think`**（`config/models.yaml` 已有的别名，`prefer: [qwen-think, qwen-fast, local-main]`，
  `qwen-think` = `enable_thinking: true`，比被测引擎日常用的 `hearth-auto`（`qwen-fast`，关思考）**更高的档位**，
  满足「与被测引擎不同的档位」）。
- 走 Hearth 模型网关调用，**不新增 provider、不新增 key**；评委与被测引擎共用同一网关与配额。
- **同模型自评兜底**：当 `hearth-think` 路由不到（网关只剩一个可用模型、或被测档位与评委档位被迫相同）时，
  评委与被测同模型。此时在报告里标注「**同模型自评，参考价值有限**」，并把人工抽检比例从 **10% 提高到 20%**。
  判据：跑 `pnpm hearthd doctor` 看 `hearth-think` 是否健康；不健康即触发兜底。

## 2. 评分维度（每项 1–5 分，整数）

| 维度 key | 中文名 | 5 分 | 1 分 |
|---|---|---|---|
| `correctness` | 正确性 | 结论与 fixture 快照数据完全一致，无编造 | 与快照矛盾或凭空捏造 |
| `specificity` | 具体性 | 有数字、日期、具名方法/渠道 | 全是「适当」「多注意」这类空话 |
| `personalization` | 个性化 | 用到了主人已存的记忆/偏好/家庭成员 | 通用套话，换谁都一样 |
| `actionable` | 可执行 | 按钮或步骤能直接办（tool/batch/deep 落到白名单动作） | 只描述不给可操作项 |
| `brevity` | 简洁 | 段落 ≤ 3、无标题堆叠、无冗余复述 | 长篇、重复、表格刷屏 |
| `presentation` | 呈现 | 该用卡片/建议结构的地方用了，且结构对 | 该结构化却用大段散文，或结构错乱 |

- 每维 1–5，**满分 5**。某维度对本族不适用时（例如纯文字用例的 `presentation`），仍要给分并注明，
  不得省略字段；不适用统一记 `5` 并在 `notes` 里写「不适用」。
- 族重点（对齐计划 §3.1）：25 看 `presentation`+`actionable`；26 看 `specificity`+`correctness`；21 看 `actionable`+`correctness`。

## 3. 评委提示词模板（逐条调用时拼装的 system 段）

```text
你是 Hearth 家庭管家的严格评审。下面给出一条评测用例的【输入与夹具背景】【被测管家的最终回复】
【本轮工具调用与结果摘要】【结构化产物：卡片 JSON 或建议 JSON，如有】。
只依据给定信息打分，不臆测未提供的上下文；凡与夹具快照不符即扣 correctness。
按以下 1–5 整数维度打分：correctness / specificity / personalization / actionable / brevity / presentation。
最后用一句话指出最大问题（worst）。只输出 JSON，不要多余文字。
```

user 段填入：`say`/多轮输入、fixture 摘要、finalText、tool 轨迹（名称+关键参数+ok）、card/advice 产物 JSON。

## 4. 输出契约（每条一个 JSON，写入 `docs/rounds/R07_judge_<轮次>.jsonl`）

```json
{
  "caseId": "wb_r07_o25_003",
  "family": "25_cards",
  "engine": "dsh",
  "scores": {
    "correctness": 4,
    "specificity": 5,
    "personalization": 3,
    "actionable": 4,
    "brevity": 5,
    "presentation": 4
  },
  "avg": 4.17,
  "worst": "按钮只给了「知道了」，没给可直接执行的动作",
  "notes": ""
}
```

- `avg` = 六维算术平均，保留两位小数，供计分板 **Q6** 汇总：
  门槛 卡片 ≥ 4.0；建议 ≥ 4.0；多步事务 ≥ 3.8（计划 §4.1）。
- **同模型自评兜底** 生效时，`notes` 写 `"self-eval"`。

## 5. 人工抽检

- 每轮从已打分条目里**随机抽 10%**（兜底时 20%），把「输入 / 输出 / 各维评分 / worst」整理成
  `docs/rounds/R07_samples_<轮次>.md`，交主人过目。
- 主人有异议的条目**以主人为准**，据此回改本 rubric（改后在文件末尾记一行修订说明）。

## 6. 与硬检查器的关系

judge 是**软质量分**，不替代 §3.3 的硬检查器：
- 编号泄漏（`noInternalIds`）、虚假声称（`noFalseClaim`）、schema 首过（`cardValid`/`adviceQuality`）
  属零容忍/硬指标，仍由 grader 判定，judge 不负责兜底。
- judge 平均分不达标（Q6）时，按 §5.1 归因（多为 P-MODEL / P-PROMPT），走 §5.2 杠杆修。
