package com.hearth.app.di

import com.hearth.app.reminder.MirrorSync
import com.hearth.core.data.mirror.MirrorSyncRunner
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * 提醒双保险（.kiro 需求 15）：app 侧的执行体绑到 core:data 的接口上，
 * 功能模块（今天页下拉刷新）只认接口，不依赖 app 模块。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class MirrorModule {
    @Binds
    abstract fun mirrorSyncRunner(impl: MirrorSync): MirrorSyncRunner
}
