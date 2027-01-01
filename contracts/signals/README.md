# 信号规则（contracts/signals）

手机把通知、短信等“信号”在本机过滤、分类、抽取后上报给 Hearth。规则的权威定义在服务端 `packages/signals/src/rules.ts`，安卓端 `core/signals` 按同样的规则实现。修改时两处同步更新，并跑一遍 `packages/signals/test` 中的样本用例。

## 处理顺序

1. **来源白名单**：只处理用户允许的 App（通知）或全部短信（短信开关打开时）。
2. **丢弃验证码**：命中 `otp` 规则的内容在手机上直接丢弃，不存储、不上报。
3. **分类与抽取**：按下表的规则识别类型并抽取字段；一条内容可能命中多个规则，取优先级最高的一条。
4. **上报**：`POST /api/v1/signals`，内容为结构化字段 + 原文。原文只进入家庭信任区，服务端保存 30 天后删除。

## 类型

| kind          | 含义                       | 主要字段                                                                                                               |
| ------------- | -------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `parcel`      | 快递到站 / 派送 / 签收     | `code` 取件码、`station` 驿站或快递柜、`carrier` 快递公司、`tracking` 运单号、`state`（arrived / delivering / signed） |
| `bill`        | 账单 / 应还款              | `issuer` 发卡行或机构、`amount`、`dueDate`、`cardTail`                                                                 |
| `payment`     | 动账（消费 / 入账）        | `direction`（out / in）、`amount`、`merchant`、`cardTail`、`balance`                                                   |
| `trip`        | 火车 / 航班行程            | `mode`（train / flight）、`number` 车次或航班号、`departAt`、`from`、`to`、`seat`、`gate`                              |
| `appointment` | 预约（医院、银行、政务等） | `org`、`at`、`dept`                                                                                                    |
| `otp`         | 验证码（永不上报）         | —                                                                                                                      |
