package com.hearth.app.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hearth.app.MainActivity
import com.hearth.app.R
import com.hearth.app.reminder.ReminderAlarmReceiver

object Notifications {
    /**
     * 到点提醒的渠道。旧渠道 "reminders" 在荣耀上被系统降成了「默认」重要性（锁屏只响声、不弹横幅），
     * App 改不了已存在渠道的重要性，所以换一个新 id 按「紧急」重建，旧的删掉（V3 收敛：提醒横幅）。
     */
    const val CHANNEL_REMINDERS = "reminders_v2"
    private const val CHANNEL_REMINDERS_OLD = "reminders"
    const val CHANNEL_CONFIRMATIONS = "confirmations"
    const val CHANNEL_BUTLER = "butler"
    private const val CONFIRMATIONS_ID = 1

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        runCatching { manager.deleteNotificationChannel(CHANNEL_REMINDERS_OLD) }
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_REMINDERS, context.getString(R.string.channel_reminders), NotificationManager.IMPORTANCE_HIGH)
                    .apply {
                        description = context.getString(R.string.channel_reminders_desc)
                        enableVibration(true)
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    },
                NotificationChannel(CHANNEL_CONFIRMATIONS, context.getString(R.string.channel_confirmations), NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = context.getString(R.string.channel_confirmations_desc) },
                NotificationChannel(CHANNEL_BUTLER, "管家", NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "账单到期、快递待取、交代的事办完等管家主动告诉你的事" },
            ),
        )
    }

    private fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openApp(context: Context, destination: String, openedOutbox: String? = null): PendingIntent = PendingIntent.getActivity(
        context,
        // 每条推送一个请求码，否则 extras 会被后一条覆盖
        (destination + (openedOutbox ?: "")).hashCode(),
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_DESTINATION, destination)
            .apply { openedOutbox?.let { putExtra(EXTRA_OPENED_OUTBOX, it) } },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 通知强调色（与界面主色一致：清爽的蓝）。 */
    private val ACCENT: Int = android.graphics.Color.parseColor("#0A8FE0")

    /** 从管家推送点进来时带上收件箱条目 ID，MainActivity 据此上报“被点开”。 */
    const val EXTRA_OPENED_OUTBOX = "opened_outbox"

    /** 提醒通知：标题 + 时间/备注，附带“完成”按钮。hidePreview 时锁屏只显示“你有一条提醒”。 */
    fun showReminder(context: Context, reminderId: String, title: String, body: String?, hidePreview: Boolean) {
        if (!canPost(context)) return
        val complete = PendingIntent.getBroadcast(
            context,
            reminderId.hashCode(),
            Intent(context, ReminderAlarmReceiver::class.java)
                .setAction(ReminderAlarmReceiver.ACTION_COMPLETE)
                .putExtra(ReminderAlarmReceiver.EXTRA_ID, reminderId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 请求码与“完成”错开，否则两个 PendingIntent 会互相覆盖
        val snooze = PendingIntent.getBroadcast(
            context,
            reminderId.hashCode() xor 0x5A5A,
            Intent(context, ReminderAlarmReceiver::class.java)
                .setAction(ReminderAlarmReceiver.ACTION_SNOOZE)
                .putExtra(ReminderAlarmReceiver.EXTRA_ID, reminderId)
                .putExtra(ReminderAlarmReceiver.EXTRA_TITLE, title)
                .putExtra(ReminderAlarmReceiver.EXTRA_NOTE, body),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("你有一条提醒")
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(if (hidePreview) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.DEST_REMINDERS))
            .addAction(0, context.getString(R.string.action_complete), complete)
            .addAction(0, context.getString(R.string.action_snooze), snooze)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(reminderId.hashCode(), notification) }
    }

    /**
     * 管家推送（收件箱拉取）：推送带“已处理 / 稍后”按钮，交代的事完成后点按打开对应页面。
     * 通知 ID 用收件箱条目 ID，重复拉取不会重复弹出。
     */
    /** 智能体主动发来的一条（智能体团队）：标题带名字，点开直接进它的会话。 */
    fun showAgent(context: Context, key: String, title: String, body: String, urgent: Boolean, conversationId: String) {
        if (!canPost(context)) return
        val intent = PendingIntent.getActivity(
            context,
            ("conv:$key").hashCode(),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_CONVERSATION, conversationId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (urgent) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setPublicVersion(NotificationCompat.Builder(context, CHANNEL_BUTLER).setSmallIcon(R.drawable.ic_notification).setContentTitle("管家有新消息").build())
            .setAutoCancel(true)
            .setContentIntent(intent)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(key.hashCode(), n) }
    }

    fun showButler(context: Context, item: com.hearth.core.model.OutboxItem, hidePreview: Boolean) {
        if (!canPost(context)) return
        val notifId = item.id.hashCode()
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("管家有新消息")
            .build()
        val destination = when {
            item.ref.taskId != null -> MainActivity.DEST_TODAY
            item.ref.reminderId != null -> MainActivity.DEST_REMINDERS
            else -> MainActivity.DEST_TODAY
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(item.title)
            .setContentText(item.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(item.body))
            .setPriority(if (item.priority >= 4) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(if (hidePreview) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            // 隐式反馈（docs/LEAP.md L4.2）：点开 → opened（MainActivity 上报）；划掉 → ignored
            .setContentIntent(openApp(context, destination, openedOutbox = item.id))
            .setDeleteIntent(
                PendingIntent.getBroadcast(
                    context,
                    (item.id + "dismiss").hashCode(),
                    Intent(context, NudgeActionReceiver::class.java)
                        .setAction(NudgeActionReceiver.ACTION_DISMISSED)
                        .putExtra(NudgeActionReceiver.EXTRA_OUTBOX, item.id),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        item.ref.nudgeId?.let { nudgeId ->
            builder.addAction(0, "已处理", nudgeAction(context, NudgeActionReceiver.ACTION_DONE, nudgeId, notifId))
            builder.addAction(0, "1 小时后", nudgeAction(context, NudgeActionReceiver.ACTION_SNOOZE, nudgeId, notifId))
            builder.addAction(0, "别再提", nudgeAction(context, NudgeActionReceiver.ACTION_MUTE, nudgeId, notifId))
        }
        // 主动发现（需求 28.4）：前两个建议动作做成按钮，点一下交给管家办；再加一个“别再提”
        item.ref.insightId?.let { insightId ->
            item.ref.insightActions.take(2).forEachIndexed { idx, label ->
                builder.addAction(0, label, insightAction(context, NudgeActionReceiver.ACTION_INSIGHT_ACT, insightId, notifId, idx))
            }
            builder.addAction(0, "别再提", insightAction(context, NudgeActionReceiver.ACTION_INSIGHT_NEVER, insightId, notifId, -1))
        }
        // 等你决定（需求 11.4）：决定题直接把选项做成按钮；待确认操作只有“确认 / 不用”。
        // 最多 3 个按钮（通知栏装不下更多），点完就地换成“已选择：X”，不重复弹
        val choices = when {
            item.ref.options.isNotEmpty() -> item.ref.options.take(3)
            item.ref.pendingId != null -> listOf("确认", "不用")
            else -> emptyList()
        }
        if (choices.isNotEmpty()) {
            choices.forEachIndexed { idx, label ->
                builder.addAction(0, label, decisionAction(context, item, idx, notifId))
            }
        }
        // 放手档位升档提议（需求 12.3、docs/R05_PLAN.md W11.5）：通知上直接点头。
        // 目标档位由服务端按 +1 算，App 只交类别名；「先不用」不调接口——服务端没有拒绝端点，
        // 也不承诺“以后不再问”，只把这条通知就地换成一句实话（硬限制始终要本人确认，与档位无关）。
        item.ref.autonomyUpgrade?.let { category ->
            builder.addAction(0, "好", autonomyAction(context, item.id, category, item.title, notifId, accept = true))
            builder.addAction(0, "先不用", autonomyAction(context, item.id, category, item.title, notifId, accept = false))
        }
        runCatching { NotificationManagerCompat.from(context).notify(notifId, builder.build()) }
    }

    /** 升档提议按钮的 Intent：accept=false 只负责把通知换成实话，不发起网络请求。 */
    private fun autonomyAction(
        context: Context,
        outboxId: String,
        category: String,
        title: String,
        notifId: Int,
        accept: Boolean,
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        (outboxId + "autonomy" + accept).hashCode(),
        Intent(context, NudgeActionReceiver::class.java)
            .setAction(if (accept) NudgeActionReceiver.ACTION_AUTONOMY_UPGRADE else NudgeActionReceiver.ACTION_AUTONOMY_KEEP)
            .putExtra(NudgeActionReceiver.EXTRA_OUTBOX, outboxId)
            .putExtra(NudgeActionReceiver.EXTRA_CATEGORY, category)
            .putExtra(NudgeActionReceiver.EXTRA_TITLE, title)
            .putExtra(NudgeActionReceiver.EXTRA_NOTIF, notifId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 决定按钮的 Intent：带上待确认编号 / 事务 ID 与选项文字，接收端据此调接口。 */
    private fun decisionAction(context: Context, item: com.hearth.core.model.OutboxItem, index: Int, notifId: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            (item.id + "decide" + index).hashCode(),
            Intent(context, NudgeActionReceiver::class.java)
                .setAction(NudgeActionReceiver.ACTION_DECIDE)
                .putExtra(NudgeActionReceiver.EXTRA_OUTBOX, item.id)
                .putExtra(NudgeActionReceiver.EXTRA_PENDING, item.ref.pendingId)
                .putExtra(NudgeActionReceiver.EXTRA_MATTER, item.ref.matterId)
                .putExtra(NudgeActionReceiver.EXTRA_TITLE, item.title)
                .putExtra(NudgeActionReceiver.EXTRA_INDEX, index)
                .putExtra(NudgeActionReceiver.EXTRA_OPTIONS, item.ref.options.toTypedArray())
                .putExtra(NudgeActionReceiver.EXTRA_NOTIF, notifId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** 决定已点：把原来那条通知换成一句安静的“已选择：X”，不响铃。 */
    fun showDecided(context: Context, notifId: Int, title: String, choice: String) {
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText("已选择：$choice")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.DEST_TODAY))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    /** 拍板没成功（家里连不上 / 已经被处理过）：不静默吞掉，通知里如实说一句。 */
    fun showDecisionFailed(context: Context, notifId: Int, title: String) {
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText("没办成：可能家里连不上，或这件事已经被处理。打开 App 在“待我处理”里再看一眼")
            .setStyle(NotificationCompat.BigTextStyle().bigText("没办成：可能家里连不上，或这件事已经被处理。打开 App 在“待我处理”里再看一眼"))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.DEST_TODAY))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    /** 升档已点头：把原通知换成“已改成：X”，并说明以后这类事怎么办（不响铃）。 */
    fun showUpgraded(context: Context, notifId: Int, title: String, label: String) {
        if (!canPost(context)) return
        val body = "已改成「$label」。付款、签署、医疗决定这类硬限制，以后也照样要你本人确认"
        val notification = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText("已改成：$label")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.DEST_SETTINGS))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    /** 升档被摇头：什么都没改，如实说一句，不去承诺“以后不再提议”。 */
    fun showKept(context: Context, notifId: Int, title: String) {
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText("已保持现在的做法：这类事还是先问过你")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.DEST_SETTINGS))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    /** 点头没成功（家里连不上 / 家里未启用档位）：不静默吞掉，也不假装改好了。 */
    fun showUpgradeFailed(context: Context, notifId: Int, title: String, reason: String?) {
        if (!canPost(context)) return
        val body = "没改成：${reason ?: "家里连不上"}。档位还是原来的，打开 App 在“设置 → 放手档位”里再看一眼"
        val notification = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText("没改成：档位还是原来的")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.DEST_SETTINGS))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    private fun nudgeAction(context: Context, action: String, nudgeId: String, notifId: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            (nudgeId + action).hashCode(),
            Intent(context, NudgeActionReceiver::class.java)
                .setAction(action)
                .putExtra(NudgeActionReceiver.EXTRA_NUDGE, nudgeId)
                .putExtra(NudgeActionReceiver.EXTRA_NOTIF, notifId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun insightAction(context: Context, action: String, insightId: String, notifId: Int, index: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            (insightId + action + index).hashCode(),
            Intent(context, NudgeActionReceiver::class.java)
                .setAction(action)
                .putExtra(NudgeActionReceiver.EXTRA_INSIGHT, insightId)
                .putExtra(NudgeActionReceiver.EXTRA_INDEX, index)
                .putExtra(NudgeActionReceiver.EXTRA_NOTIF, notifId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    fun cancel(context: Context, notifId: Int) = NotificationManagerCompat.from(context).cancel(notifId)

    /**
     * 镜像闹钟到点（需求 15.2、15.5）：标题与说明都来自服务端镜像条目，通知 ID 用去重键，
     * 同一条重复回报不会再弹一次。提醒类带「完成 / 稍后」，截止节点只提醒这一声。
     * late = 漏发后补弹的，正文里如实说一句，不假装准时。
     */
    fun showMirror(context: Context, key: String, title: String, body: String?, hidePreview: Boolean, reminderId: String? = null, late: Boolean = false) {
        if (!canPost(context)) return
        val text = if (late) (if (body.isNullOrBlank()) "这条迟到了" else "$body（这条迟到了）") else body
        val builder = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(if (hidePreview) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_REMINDERS)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(if (late) "提醒补到了" else "你有一条提醒")
                    .build(),
            )
            .setAutoCancel(true)
        if (reminderId != null) {
            val complete = PendingIntent.getBroadcast(
                context,
                (key + "done").hashCode(),
                Intent(context, ReminderAlarmReceiver::class.java)
                    .setAction(ReminderAlarmReceiver.ACTION_COMPLETE)
                    .putExtra(ReminderAlarmReceiver.EXTRA_ID, reminderId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val snooze = PendingIntent.getBroadcast(
                context,
                (key + "snooze").hashCode(),
                Intent(context, ReminderAlarmReceiver::class.java)
                    .setAction(ReminderAlarmReceiver.ACTION_SNOOZE)
                    .putExtra(ReminderAlarmReceiver.EXTRA_ID, reminderId)
                    .putExtra(ReminderAlarmReceiver.EXTRA_TITLE, title)
                    .putExtra(ReminderAlarmReceiver.EXTRA_NOTE, body),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setContentIntent(openApp(context, MainActivity.DEST_REMINDERS))
                .addAction(0, context.getString(R.string.action_complete), complete)
                .addAction(0, context.getString(R.string.action_snooze), snooze)
        } else {
            // 事务的截止节点：点开到「今天」页看这件事
            builder.setContentIntent(openApp(context, MainActivity.DEST_TODAY))
        }
        runCatching { NotificationManagerCompat.from(context).notify(key.hashCode(), builder.build()) }
    }

    fun cancelReminder(context: Context, reminderId: String) {
        NotificationManagerCompat.from(context).cancel(reminderId.hashCode())
    }

    /** 待确认通知：只显示数量，不显示具体内容。 */
    fun showConfirmations(context: Context, count: Int) {
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_CONFIRMATIONS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle(context.getString(R.string.notification_confirmations_title))
            .setContentText(context.getString(R.string.notification_confirmations_body, count))
            .setNumber(count)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, MainActivity.DEST_TODAY))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(CONFIRMATIONS_ID, notification) }
    }

    fun cancelConfirmations(context: Context) = NotificationManagerCompat.from(context).cancel(CONFIRMATIONS_ID)

    private const val CONTACT_ID = 2

    /**
     * 管家失联（docs/TAKEOVER.md 第 0 阶段心跳）：家里主机停电、断网或重启时，主人要知道管家停摆了。
     * 本机闹钟提醒不受影响，通知里如实说明。
     */
    fun showLostContact(context: Context, duration: String) {
        if (!canPost(context)) return
        val body = "已经 $duration 联系不上家里的管家。已同步到手机的提醒照常响，新的账单、截止提醒可能收不到。请检查家里主机和网络。"
        val notification = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle("管家失联")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context, MainActivity.DEST_TODAY))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(CONTACT_ID, notification) }
    }

    /** 恢复联系：替换掉失联通知，不响铃。 */
    fun showRecovered(context: Context, downtime: String) {
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_BUTLER)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setContentTitle("管家已恢复")
            .setContentText("中断了约 $downtime，期间的事会补上")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setAutoCancel(true)
            .setTimeoutAfter(6 * 60 * 60 * 1000L)
            .setContentIntent(openApp(context, MainActivity.DEST_TODAY))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(CONTACT_ID, notification) }
    }
}
