package com.hearth.app.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.hearth.core.data.repository.ButlerRepository
import com.hearth.core.model.FeedbackVerdict
import com.hearth.core.network.FeedbackSignal
import com.hearth.core.model.SnoozeOption
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 管家推送上的按钮：已处理 / 1 小时后 / 别再提，直接回写服务端，不用打开 App。 */
@AndroidEntryPoint
class NudgeActionReceiver : BroadcastReceiver() {
    @Inject lateinit var butler: ButlerRepository
    @Inject lateinit var mind: com.hearth.core.data.repository.MindRepository
    @Inject lateinit var inbox: com.hearth.core.data.repository.InboxRepository
    @Inject lateinit var autonomy: com.hearth.core.data.repository.AutonomyRepository

    override fun onReceive(context: Context, intent: Intent) {
        // 推送被划掉（docs/LEAP.md L4.2）：记一条“被忽略”，管家每周复盘时会看到
        if (intent.action == ACTION_DISMISSED) {
            val outboxId = intent.getStringExtra(EXTRA_OUTBOX) ?: return
            val pending = goAsync()
            scope.launch {
                try {
                    butler.reportSignals(listOf(FeedbackSignal("outbox", outboxId, "ignored")))
                } finally {
                    pending.finish()
                }
            }
            return
        }
        // 主动发现上的按钮：交给管家办 / 别再提这类
        if (intent.action == ACTION_INSIGHT_ACT || intent.action == ACTION_INSIGHT_NEVER) {
            val insightId = intent.getStringExtra(EXTRA_INSIGHT) ?: return
            val index = intent.getIntExtra(EXTRA_INDEX, -1)
            Notifications.cancel(context, intent.getIntExtra(EXTRA_NOTIF, 0))
            val pending = goAsync()
            scope.launch {
                try {
                    if (intent.action == ACTION_INSIGHT_ACT && index >= 0) mind.actOnInsight(insightId, index)
                    else mind.insightFeedback(insightId, "never")
                } finally {
                    pending.finish()
                }
            }
            return
        }
        // 等你决定的按钮（需求 11.4）：通知上直接拍板，拍完把那条通知换成“已选择：X”
        if (intent.action == ACTION_DECIDE) {
            val notifId = intent.getIntExtra(EXTRA_NOTIF, 0)
            val title = intent.getStringExtra(EXTRA_TITLE) ?: "管家等你决定"
            val options = intent.getStringArrayExtra(EXTRA_OPTIONS)?.toList().orEmpty()
            val index = intent.getIntExtra(EXTRA_INDEX, -1)
            val pendingId = intent.getStringExtra(EXTRA_PENDING)
            val matterId = intent.getStringExtra(EXTRA_MATTER)
            // 待确认操作：第一个按钮是“确认”，后面的是“不用”；决定题：按选项文字拍板
            val choice = when {
                pendingId != null -> if (index == 0) "确认" else "不用"
                matterId != null && index in options.indices -> options[index]
                else -> null
            } ?: return
            Notifications.cancel(context, notifId)
            val pending = goAsync()
            scope.launch {
                try {
                    val ok = when {
                        pendingId != null -> inbox.decide(pendingId, index == 0).isSuccess
                        matterId != null -> butler.decideMatter(matterId, choice).isSuccess
                        else -> false
                    }
                    if (ok) {
                        Notifications.showDecided(context, notifId, title, choice)
                    } else {
                        Notifications.showDecisionFailed(context, notifId, title)
                    }
                } finally {
                    pending.finish()
                }
            }
            return
        }
        // 放手档位升档提议（需求 12.3、docs/R05_PLAN.md W11.5）：
        // 「好」调 POST /autonomy/upgrade，目标档位由服务端算；「先不用」不碰网络（服务端没有拒绝端点），
        // 只把这条通知换成一句实话。两者都不影响硬限制——付款、签署等永远还要本人确认。
        if (intent.action == ACTION_AUTONOMY_UPGRADE || intent.action == ACTION_AUTONOMY_KEEP) {
            val notifId = intent.getIntExtra(EXTRA_NOTIF, 0)
            val title = intent.getStringExtra(EXTRA_TITLE) ?: "管家想放手一点"
            val category = intent.getStringExtra(EXTRA_CATEGORY)
            Notifications.cancel(context, notifId)
            if (intent.action == ACTION_AUTONOMY_KEEP) {
                Notifications.showKept(context, notifId, title)
                return
            }
            if (category == null) return
            val pending = goAsync()
            scope.launch {
                try {
                    autonomy.acceptUpgrade(category)
                        .fold(
                            onSuccess = { Notifications.showUpgraded(context, notifId, title, it.label.ifBlank { "档 ${it.level}" }) },
                            onFailure = { Notifications.showUpgradeFailed(context, notifId, title, it.message) },
                        )
                } finally {
                    pending.finish()
                }
            }
            return
        }
        val nudgeId = intent.getStringExtra(EXTRA_NUDGE) ?: return
        Notifications.cancel(context, intent.getIntExtra(EXTRA_NOTIF, 0))
        val pending = goAsync()
        scope.launch {
            try {
                when (intent.action) {
                    ACTION_DONE -> butler.feedback(nudgeId, FeedbackVerdict.Acted)
                    ACTION_SNOOZE -> butler.snooze(nudgeId, SnoozeOption.OneHour)
                    ACTION_MUTE -> butler.feedback(nudgeId, FeedbackVerdict.Mute)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_DONE = "com.hearth.app.NUDGE_DONE"
        const val ACTION_SNOOZE = "com.hearth.app.NUDGE_SNOOZE"
        const val ACTION_MUTE = "com.hearth.app.NUDGE_MUTE"
        const val ACTION_DISMISSED = "com.hearth.app.OUTBOX_DISMISSED"
        const val ACTION_INSIGHT_ACT = "com.hearth.app.INSIGHT_ACT"
        const val ACTION_INSIGHT_NEVER = "com.hearth.app.INSIGHT_NEVER"
        const val ACTION_DECIDE = "com.hearth.app.DECIDE"
        const val ACTION_AUTONOMY_UPGRADE = "com.hearth.app.AUTONOMY_UPGRADE"
        const val ACTION_AUTONOMY_KEEP = "com.hearth.app.AUTONOMY_KEEP"
        const val EXTRA_INSIGHT = "insight"
        const val EXTRA_INDEX = "index"
        const val EXTRA_OUTBOX = "outbox"
        const val EXTRA_NUDGE = "nudge"
        const val EXTRA_NOTIF = "notif"
        const val EXTRA_PENDING = "pending"
        const val EXTRA_MATTER = "matter"
        const val EXTRA_OPTIONS = "options"
        const val EXTRA_TITLE = "title"

        /** 升档提议属于哪一类事（reminder/finance/matter/memory/family/device/other） */
        const val EXTRA_CATEGORY = "category"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
