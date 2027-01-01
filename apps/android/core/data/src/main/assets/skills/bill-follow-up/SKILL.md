---
name: bill-follow-up
description: 账单，缴费，欠费，还款，物业费，水电燃气
version: 1
---
# 账单跟进
目的：账单不逾期、不重复缴。
做法：
1. 短信或邮件里的缴费通知，用 matter_upsert 记一件事，kind=bill，due 取截止日；金额写进标题。
2. 同一笔账单已经有事项就不要再建（先 matter_list 看）。
3. 主人说"缴了"，用 matter_update status=done；如果说了金额，再 txn_add 记一笔支出。
4. 截止前一天和当天程序会自动提醒，不用你另外设提醒。
不要：替主人付款。付款永远由主人本人完成。
