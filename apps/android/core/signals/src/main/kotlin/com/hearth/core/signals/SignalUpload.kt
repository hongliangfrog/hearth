package com.hearth.core.signals

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.hearth.core.data.repository.SignalRepository
import com.hearth.core.data.session.SessionStore
import com.hearth.core.model.HearthException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/** 上传信号队列。未配对时不上传（保留在本机，配对后再传）。 */
@HiltWorker
class SignalUploadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val session: SessionStore,
    private val signals: SignalRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (session.current() == null) return Result.success()
        val r = signals.flush()
        val e = r.exceptionOrNull() as? HearthException
        return when {
            r.isSuccess -> Result.success()
            e?.isUnauthorized == true -> Result.success()
            e != null && e.status in 400..499 && e.status != 429 -> Result.success() // 已计入失败次数
            else -> Result.retry()
        }
    }
}

object SignalUpload {
    private const val NAME = "hearth-signals"

    /**
     * 稍后上传：短时间内的多条信号合并为一次请求（APPEND_OR_REPLACE + 初始延迟 20 秒）。
     */
    fun soon(context: Context) {
        val request = OneTimeWorkRequestBuilder<SignalUploadWorker>()
            .setInitialDelay(20, TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(NAME)
}

/** 系统授权状态（供入职与设置页展示）。 */
object SignalAccess {
    fun notificationListenerEnabled(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    /** 打开“通知使用权”设置页，并尽量直接定位到本应用。 */
    fun notificationListenerSettings(context: Context): android.content.Intent {
        val component = ComponentName(context, HearthNotificationListener::class.java).flattenToString()
        return android.content.Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            .putExtra(":settings:fragment_args_key", component)
    }
}
