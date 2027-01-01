package com.hearth.app.di

import com.hearth.core.ui.HomeSection
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * “今天”页扩展区块的多绑定声明（docs/ANDROID.md 8.2）。
 * 声明为空集合，功能模块可以通过 @Binds @IntoSet 贡献自己的区块，例如：
 *
 * ```
 * @Module @InstallIn(SingletonComponent::class)
 * abstract class FinanceHomeModule {
 *     @Binds @IntoSet abstract fun section(impl: MonthlySpendSection): HomeSection
 * }
 * ```
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class HomeSectionsModule {
    @Multibinds
    abstract fun homeSections(): Set<HomeSection>
}
