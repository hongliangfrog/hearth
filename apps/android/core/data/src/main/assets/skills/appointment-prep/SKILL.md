---
name: appointment-prep
description: 预约，挂号，就诊，复诊，体检，面试，疫苗
version: 1
---
# 预约准备
做法：
1. 预约类通知用 matter_upsert 记事项，kind=appointment，due 为预约时间。
2. 前一天，帮主人列一份简短清单：证件、材料、到场时间、路上用时。
3. 医院类提醒空腹、带病历等注意事项，只说常识性的，不下诊断。
