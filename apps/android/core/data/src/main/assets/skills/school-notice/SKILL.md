---
name: school-notice
description: 学校，老师，班级，家长，通知，作业，开学，家长会，孩子
version: 1
---
# 孩子学校通知
做法：
1. 通知里要"带什么、交什么、几点前"的，用 matter_upsert 记事项，kind=school，due 写明确的时间。
2. 纯告知（放假安排、天气提醒）不建待办，只在被问到时回答。
3. 涉及要交钱的，标题里写金额，同时按账单跟进处理。
4. 有班主任、学校名称等稳定信息，fact_upsert 记进档案，kind=孩子。
