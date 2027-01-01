package com.hearth.feature.chat

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import kotlinx.serialization.Serializable

/** 会话列表（底部导航的一级页面）。 */
@Serializable
data object ChatsDestination

/**
 * 会话页。conversationId 为空表示新建会话；prefill 为输入框预填内容（例如“请记住：”）。
 */
@Serializable
data class ConversationDestination(
    val conversationId: String? = null,
    val prefill: String? = null,
    /** 新建会话时：true 表示在手机上运行智能体（docs/AGENT_RUNTIMES.md 第 4 章、docs/PHONE_AGENT.md） */
    val onDevice: Boolean = false,
    /** onDevice 时使用手机上的 DeepSeek Harness（Termux）；否则使用 App 内置的云端直连循环 */
    val harness: Boolean = false,
    /** 从系统助手入口进来：打开后立即开始听（docs/BENCHMARK.md T5） */
    val listen: Boolean = false,
    /**
     * 专家建议讨论横幅（R06 M7 B-13）：从建议页「继续讨论」进来时带上绑定对象，
     * 顶部显示「正在讨论：… · 第 N 版 · 查看建议」；adviceKind 为空则不显示。
     */
    val adviceKind: String? = null,
    val adviceSubjectId: String? = null,
    val adviceTitle: String? = null,
    val adviceVersion: Int = 0,
    /** 打开后立刻把 prefill 发出去（「转给 XX」） */
    val autoSend: Boolean = false,
)

/** 历史对话：升级前按话题建的老会话（智能体团队）。 */
@Serializable
data object TopicsDestination

/** 团队（底部导航「团队」）：所有智能体，点开是资料卡。 */
@Serializable
data object TeamDestination

/** 一位智能体的资料卡。 */
@Serializable
data class AgentProfileDestination(val agentId: String)

/** 打开某位智能体的会话；prefill + autoSend 用来「转给 XX」。 */
fun NavController.openAgentThread(agentId: String, prefill: String? = null, autoSend: Boolean = false) =
    navigate(ConversationDestination(conversationId = com.hearth.core.data.agent.LocalChatStore.agentThreadId(agentId), prefill = prefill, autoSend = autoSend))

fun NavController.openConversation(id: String) = navigate(ConversationDestination(conversationId = id))

/** 从建议页打开绑定会话：带讨论横幅与建议对象，供「查看建议」回跳。 */
fun NavController.openAdviceConversation(
    conversationId: String,
    prefill: String?,
    kind: String,
    id: String?,
    title: String,
    version: Int,
) = navigate(
    ConversationDestination(
        conversationId = conversationId,
        prefill = prefill,
        adviceKind = kind,
        adviceSubjectId = id,
        adviceTitle = title,
        adviceVersion = version,
    ),
)

fun NavController.newConversation(prefill: String? = null, onDevice: Boolean = false, harness: Boolean = false, listen: Boolean = false) =
    navigate(ConversationDestination(prefill = prefill, onDevice = onDevice || harness, harness = harness, listen = listen))

fun NavGraphBuilder.chatsScreen(
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onSettings: () -> Unit,
    onNewOnDevice: () -> Unit = {},
    onTasks: () -> Unit = {},
    onNewPhoneHarness: () -> Unit = {},
    guest: Boolean = false,
    onOpenPairing: () -> Unit = {},
    onOpenTopics: () -> Unit = {},
    onBack: () -> Unit = {},
) {
    composable<ChatsDestination> {
        ChatsRoute(onOpen = onOpen, onNew = onNew, onSettings = onSettings, onNewOnDevice = onNewOnDevice, onTasks = onTasks, onNewPhoneHarness = onNewPhoneHarness, guest = guest, onOpenPairing = onOpenPairing, onOpenTopics = onOpenTopics)
    }
    composable<TopicsDestination> { TopicsRoute(onBack = onBack, onOpen = onOpen) }
}

/** 团队页和资料卡。 */
fun NavGraphBuilder.teamScreens(
    onOpenAgent: (String) -> Unit,
    onChat: (String) -> Unit,
    onBack: () -> Unit,
    onOpenPersona: () -> Unit,
    onOpenConversation: (String) -> Unit,
) {
    composable<TeamDestination> { TeamRoute(onOpenAgent = onOpenAgent, onChat = onChat, onOpenPersona = onOpenPersona, onOpenConversation = onOpenConversation) }
    composable<AgentProfileDestination> { AgentProfileRoute(onBack = onBack, onChat = onChat) }
}

fun NavGraphBuilder.conversationScreen(
    onBack: () -> Unit,
    onOpenConfirmations: () -> Unit,
    onOpenMemory: (String) -> Unit = {},
    /** 顶栏的「在哪里办」标记点哪里（docs/R05_PLAN.md W11.1，需求 17.2） */
    onOpenEndpoint: () -> Unit = {},
    /** 建议讨论横幅「查看建议」：回建议页（R06 M7 B-13） */
    onOpenAdvice: (kind: String, id: String?, title: String) -> Unit = { _, _, _ -> },
    /** 智能体团队：转给某位同事（agentId, 那句话）、看资料卡 */
    onForward: (String, String) -> Unit = { _, _ -> },
    onOpenAgent: (String) -> Unit = {},
) {
    composable<ConversationDestination> {
        ConversationRoute(
            onBack = onBack,
            onOpenConfirmations = onOpenConfirmations,
            onOpenMemory = onOpenMemory,
            onOpenEndpoint = onOpenEndpoint,
            onOpenAdvice = onOpenAdvice,
            onForward = onForward,
            onOpenAgent = onOpenAgent,
        )
    }
}
