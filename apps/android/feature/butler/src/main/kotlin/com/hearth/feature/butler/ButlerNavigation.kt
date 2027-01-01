package com.hearth.feature.butler

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.hearth.core.ui.HomeSection
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.serialization.Serializable

@Serializable data object GoalsDestination
@Serializable data object FinanceDestination
@Serializable data object ButlerSetupDestination
@Serializable data object JournalDestination
@Serializable data object TasksDestination
@Serializable data object DeviceAgentDestination
@Serializable data object PhoneHarnessDestination

/** 手机上的 Hearth（Termux 里的 Phone_Core）状态与安装引导（docs/R05_PLAN.md W11.2） */
@Serializable data object TermuxDestination

/** 助手主页（底部导航第五个标签，一级页面） */
@Serializable data object AssistantDestination

fun NavGraphBuilder.butlerScreens(
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit = {},
    /** 新建计划：进入对话，预填引导语 */
    onNewPlan: () -> Unit = {},
    /** 助手主页需要的跳转（设置、权限、发现等）；由外壳提供 */
    navigator: com.hearth.core.ui.HomeNavigator? = null,
) {
    if (navigator != null) {
        composable<AssistantDestination> { AgentHomeRoute(navigator, onOpenDiary = navigator::openReviews) }
    }
    composable<PlansDestination> { PlansRoute(onBack = onBack, onNewPlan = onNewPlan) }
    composable<StewardDestination> { entry ->
        val route = entry.toRoute<StewardDestination>()
        StewardRoute(focus = route.focus, onBack = onBack, onOpenConversation = onOpenConversation)
    }
    composable<TasksDestination> { TasksRoute(onBack, onOpenConversation) }
    composable<DeviceAgentDestination> { DeviceAgentRoute(onBack) }
    composable<PhoneHarnessDestination> { PhoneHarnessRoute(onBack) }
    composable<TermuxDestination> { TermuxRoute(onBack) }
    composable<GoalsDestination> { GoalsRoute(onBack) }
    composable<JournalDestination> { JournalRoute(onBack) }
    composable<FinanceDestination> { FinanceRoute(onBack) }
    composable<ButlerSetupDestination> { SetupRoute(onBack = onBack, onDone = onBack) }
    // 懂我的管家（需求 23、26–29）
    composable<MindDestination> { MindRoute(onBack) }
    composable<ReviewsDestination> { ReviewsRoute(onBack) }
    composable<TraitsDestination> { TraitsRoute(onBack) }
    composable<UsageLogDestination> { UsageLogRoute(onBack) }
    composable<PermissionsDestination> { PermissionRoute(onBack) }
}

/** 向“今天”页贡献管家简报区块（docs/ANDROID.md 8.2 扩展点）。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ButlerHomeModule {
    @Binds
    @IntoSet
    abstract fun briefing(impl: BriefingSection): HomeSection

    /** 等你决定 + 管家发现 */
    @Binds
    @IntoSet
    abstract fun insights(impl: InsightSection): HomeSection

    /** 本轮读取：管家最近一次工作读了什么 */
    @Binds
    @IntoSet
    abstract fun readout(impl: ReadoutSection): HomeSection
}
