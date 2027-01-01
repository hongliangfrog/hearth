# Hearth 安卓客户端

设计与架构见 [docs/ANDROID.md](../../docs/ANDROID.md)。

## 打开与运行

1. 用 Android Studio（Ladybug 2024.2 或更新）打开本目录 `apps/android`。
   仓库没有提交 Gradle Wrapper 的 jar，Android Studio 会按 `gradle/wrapper/gradle-wrapper.properties` 自动下载 Gradle 8.11.1。
   命令行构建时先执行一次 `gradle wrapper --gradle-version 8.11.1` 生成 `gradlew`。
2. 选择 `app` 运行配置，安装调试版（包名 `com.hearth.app.debug`）。
3. 在家里的主机上签发设备令牌：

   ```bash
   pnpm hearthd token issue-device --label 我的手机 --url https://hearth.xxx.ts.net
   ```

   输出里有令牌和一个 `hearth://pair?...` 配对链接：在手机上打开链接可自动完成配对，也可以手动填写地址和令牌。

   模拟器连本机开发服务时，地址填 `http://10.0.2.2:8700`（只有调试版允许明文 HTTP）。

## 模块

```text
app                  应用壳：Activity、导航、主题、后台同步、通知、本机闹钟、应用锁
core/model           领域模型（纯 Kotlin）
core/designsystem    主题令牌与通用组件
core/network         Retrofit 接口、SSE 对话流、鉴权与错误处理
core/data            仓库、会话与令牌加密存储、提醒缓存、本机偏好
core/ui              跨功能 UI 契约：首页区块、工具展示、时间格式、Markdown、提醒行、一键动作（ActionExecutor）
core/signals         信息采集：通知监听、短信接收与导入、到家离家（家里 Wi-Fi）、离线队列上传
feature/butler       管家：今天页简报区块、家庭目标、支出、三步入职
feature/onboarding   配对
feature/today        今天（首页）、确认卡片与面板
feature/chat         会话列表、会话页（流式）
feature/reminders    提醒
feature/memory       记忆
feature/settings     设置、出网记录
build-logic          Gradle 约定插件
```

## 测试

```bash
./gradlew testDebugUnitTest
```

覆盖时间格式化（家庭时区）、提醒分组、工具名识别、服务器地址规范化、信号过滤（验证码 / 聊天 / 个人短信不采集）。

## 管家的信息采集

入职第三步按目标逐项申请，均可在系统设置中随时关闭：

| 来源       | 权限                                   | 采集范围                                                             |
| ---------- | -------------------------------------- | -------------------------------------------------------------------- |
| 短信       | `RECEIVE_SMS`、`READ_SMS`              | 仅服务类短信（106/95 号段或带【签名】）；个人短信、验证码在手机上丢弃 |
| 通知使用权 | 系统设置 → 通知使用权                  | 仅银行、快递、出行、缴费等白名单 App；聊天类 App 不读取               |
| 到家离家   | `ACCESS_FINE_LOCATION`（读 Wi-Fi 名称） | 只比较是否连着家里 Wi-Fi，不使用 GPS                                  |

采集的信号先写入本机 Room 队列（`signal_outbox`），上传成功即删除；退出登录时清空。国产手机需要把 Hearth 加入电池白名单、允许自启动，否则通知监听可能被系统停掉。
