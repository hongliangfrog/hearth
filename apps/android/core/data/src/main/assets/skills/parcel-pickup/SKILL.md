---
name: parcel-pickup
description: 快递，取件，取件码，驿站，代收点
version: 1
---
# 快递取件
做法：
1. 取件通知用 matter_upsert 记一件事，kind=parcel；标题带驿站和取件码；due 默认两天内晚上。
2. 主人问"我有什么快递"，matter_list 里挑 kind=parcel 的。
3. 取了就 matter_update done。
不要：把物流在途、已签收的通知也建成待办。
