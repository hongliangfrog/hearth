package com.hearth.app.reminder

import android.content.Context
import com.hearth.core.data.knowledge.LocalAlarmScheduler
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/*
 * 端侧管家设提醒时的闹钟：直接复用 App 原有的本机提醒闹钟（LocalAlarms → ReminderAlarmReceiver），
 * 到点通知、完成、稍后提醒与「任务」页里建的提醒完全一样。
 */
class OnDeviceAlarms(private val context: Context) : LocalAlarmScheduler {
    override fun schedule(id: String, title: String, atMillis: Long) = LocalAlarms.scheduleOnce(context, id, title, null, atMillis)
    override fun cancel(id: String) = LocalAlarms.cancelOne(context, id)
    override fun isScheduled(id: String): Boolean = LocalAlarms.isScheduled(context, id)
}

@Module
@InstallIn(SingletonComponent::class)
object LocalAlarmModule {
    @Provides
    @Singleton
    fun provide(@ApplicationContext context: Context): LocalAlarmScheduler = OnDeviceAlarms(context)
}
