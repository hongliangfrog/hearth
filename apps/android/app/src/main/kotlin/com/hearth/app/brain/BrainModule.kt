package com.hearth.app.brain

import android.content.Context
import com.hearth.app.notify.Notifications
import com.hearth.core.data.brain.BrainNotifier
import com.hearth.core.data.brain.BrainTrigger
import com.hearth.core.data.brain.DeviceActions
import com.hearth.core.data.brain.MediaProcessor
import com.hearth.core.model.OutboxItem
import com.hearth.core.model.OutboxRef
import com.hearth.core.signals.device.DeviceActionsImpl
import com.hearth.core.signals.device.MediaIngest
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.Instant
import javax.inject.Singleton

/** 把 signals / app 模块里的实现接到 core:data 里定义的接口上（core:data 不依赖它们）。 */
@Module
@InstallIn(SingletonComponent::class)
object BrainModule {
    @Provides @Singleton
    fun deviceActions(impl: DeviceActionsImpl): DeviceActions = impl

    @Provides @Singleton
    fun mediaProcessor(impl: MediaIngest): MediaProcessor = impl

    @Provides @Singleton
    fun brainTrigger(impl: BrainScheduler): BrainTrigger = impl

    @Provides @Singleton
    fun brainNotifier(@ApplicationContext context: Context): BrainNotifier = object : BrainNotifier {
        override fun notify(id: String, title: String, body: String, urgent: Boolean, conversationId: String?) {
            if (conversationId != null) {
                Notifications.showAgent(context, id, title, body, urgent, conversationId)
                return
            }
            Notifications.showButler(
                context,
                OutboxItem(id = id, title = title, body = body, priority = if (urgent) 4 else 3, ref = OutboxRef(), createdAt = Instant.now().toString()),
                hidePreview = false,
            )
        }
    }
}
