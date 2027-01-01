# 能力评测（docs/BUTLER_VISION.md 4.3）

每项模型类能力对应一个评测集。运行评测后，得分写入能力注册表（数据库 `capability_score`）；
得分达到 `packages/goals/src/capabilities.ts` 中的达标线，依赖它的休眠目标才会被提议唤醒。
换了模型、换了智能体框架，重新跑一遍即可：能力变强自动解锁，变弱自动降级。

```bash
pnpm hearthd eval capabilities            # 跑全部已有评测集
pnpm hearthd eval capabilities --only extract.freeform
```

## 评测集格式

每个文件 `<能力 id>.yaml`：

```yaml
capability: extract.freeform
alias: hearth-local # 通过模型网关调用哪个虚拟模型（个人数据评测必须走本地）
system: 你是信息抽取助手…… # 系统提示
cases:
  - input: 下周三下午三点在学校开家长会，记得带成绩单
    expect: # 回复必须是 JSON；以下字段必须出现且匹配（字符串为包含匹配）
      title: 家长会
      date: '2026-10-07'
```

评分：每条用例全部字段匹配记 1 分，否则 0 分；总分为平均值。

## 现有评测集

| 文件                    | 能力                                 | 说明                                   |
| ----------------------- | ------------------------------------ | -------------------------------------- |
| `extract.freeform.yaml` | 从非固定格式文字中抽取约定和截止日期 | 群消息、老师通知、口头约定             |
| `tool.call.yaml`        | 可靠地调用家庭工具                   | 模型能否在该调用时给出正确的工具与参数 |
| `summarize.weekly.yaml` | 汇总一周情况并给出建议               | 给定一周数据，检查是否指出关键变化     |

专业能力（错题归因、体检报告解读等）的评测集需要真实、脱敏的样本，由家庭逐步积累后补充；在此之前这些能力保持未达标，相关目标保持休眠。
