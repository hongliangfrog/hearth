package com.hearth.app.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.hearth.core.data.session.SessionStore
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * 只干一件事：领管家交给手机的动作并执行（R05 W9.3、需求 10.3）。
 *
 * 服务端的设备工具最多等 20 秒就要给管家一个答复，所以这条链路必须是 expedited 的短任务——
 * 普通后台任务在 App 退到后台时可能被推迟好几分钟，管家那轮就只会拿到“已交给手机，结果稍后出现”。
 */
@HiltWorker
class DeviceCommandsWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val session: SessionStore,
    private val senses: com.hearth.core.signals.device.DeviceSenses,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (session.current() == null) return Result.success()
        // 先把能力清单与主人的授权状态对齐（主人可能刚刚关掉某双手），再领动作
        runCatching { senses.syncManifest() }
        runCatching { senses.runCommands() }
        return Result.success()
    }
}
