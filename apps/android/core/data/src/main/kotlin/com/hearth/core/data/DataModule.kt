package com.hearth.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import com.hearth.core.data.local.HearthDatabase
import com.hearth.core.data.local.OfflineOpDao
import com.hearth.core.data.local.ReminderDao
import com.hearth.core.data.local.SignalDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DataModule {
    @Provides
    @Singleton
    fun dataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("hearth") }

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): HearthDatabase =
        Room.databaseBuilder(context, HearthDatabase::class.java, "hearth-cache.db")
            // 缓存可以随时从服务端重建：结构变化时直接重建，不写迁移
            .fallbackToDestructiveMigration()
            .build()

    @Provides
    fun reminderDao(db: HearthDatabase): ReminderDao = db.reminders()

    @Provides
    fun signalDao(db: HearthDatabase): SignalDao = db.signals()

    @Provides
    fun offlineOpDao(db: HearthDatabase): OfflineOpDao = db.offlineOps()
}
