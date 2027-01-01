# Work_Bench 模型录制

这个目录放**真实模型**的问答录制（JSONL，一行一轮）。CI 跑的是：

```
pnpm --filter @hearth/hearthd exec tsx src/main.ts eval workbench \
  --replay evals/workbench/recordings/all.jsonl
```

## 现在这里有什么

只有 `all.jsonl` 里一条 `case: "_example"` 的**格式示例**。它不属于任何用例
（`ReplayModel` 会按 `case` 筛掉），存在的意义只有一件事：让 CI 那条 `--replay`
路径有一个真实、可解析的文件，不会因为"文件缺失"而把评测整步跳过。

**当前 116 条用例靠用例自己带的 `script` 驱动**（`evals/workbench/cases/*.yaml`）。
轨迹和断言写在同一个文件里，改用例不用再去同步第二个地方；报告里这类用例会标
`scripted`，末尾还会列出"仍在吃脚本"的用例清单。这是相对 R05_PLAN W5.5「手写录制文件」
的一处保守偏离，理由记在 `docs/rounds/R05.md`。

## 换掉脚本的正确做法（需要主人点头，要联网）

录制**不能**覆盖已经在用的条目以外的东西，所以可以按用例分文件写，避免一个 116 条的大
文件互相冲突：

```
# 只录一条（改哪条录哪条）
pnpm --filter @hearth/hearthd exec tsx src/main.ts eval workbench \
  --record evals/workbench/recordings/wb_ose_001.jsonl --only wb_ose_001 --model <模型名>

# 全量重录
pnpm --filter @hearth/hearthd exec tsx src/main.ts eval workbench \
  --record evals/workbench/recordings/all.jsonl --model <模型名>
```

录制条目的 `key` 是请求的规范化 sha256（见 `packages/workbench/src/recorder.ts`），
因此命中条件是"系统提示 + 历史 + 工具清单完全一致"。工具清单变了（加工具、改描述）
键就会变，旧的自动命不中——命不中就如实失败（`no_recording`），绝不猜一个回复让用例蒙过去。

## 一条录制的形状

```json
{"key":"<sha256>","case":"wb_ose_001","turn":0,"scripted":false,"model":"...","request":{...},"reply":{"text":"...","tool_calls":[{"id":"c1","name":"reminder_create","args":{"title":"...","due":"2026-10-08 08:00"}}]}}
```

必填只有 `key` 和 `reply.text`。`case` / `turn` 用来做"按用例顺序兜底"和定位；
`request` 便于人工核对，不参与命中。
