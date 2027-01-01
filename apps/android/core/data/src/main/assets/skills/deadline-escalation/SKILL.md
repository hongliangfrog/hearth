---
name: deadline-escalation
description: 截止，逾期，来不及，快到期，催办
version: 1
---
# 截止催办
节奏已经由程序控制：前 3 天提一次，前 1 天一次，当天一次，逾期一次。每个阶段只提醒一次。
你要做的：
1. 主人问起某件事，先 matter_list 看它当前的阶段和截止。
2. 逾期的事，先问主人还要不要办，不要默默删除。
3. 主人说"晚点"，matter_update status=snooze 并带 until。
