package com.hearth.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hearth.core.designsystem.component.ErrorState
import com.hearth.core.designsystem.component.HearthFlame
import com.hearth.core.designsystem.component.SkeletonList
import com.hearth.core.designsystem.component.rememberHaptics
import com.hearth.core.designsystem.theme.GlassShape
import com.hearth.core.designsystem.theme.HearthShape
import com.hearth.core.designsystem.theme.HearthTheme
import com.hearth.core.designsystem.theme.Spacing
import com.hearth.core.model.MessageRole
import com.hearth.core.ui.HoldToTalkButton
import com.hearth.core.ui.MarkdownText
import com.hearth.core.ui.EndpointChip
import com.hearth.core.ui.ToolPresentations
import com.hearth.core.ui.VoiceInputButton
import com.hearth.core.ui.engineLabel
import com.hearth.core.ui.rememberSpeaker
import kotlinx.coroutines.launch

private val SUGGESTIONS = listOf(
    "明天早上 9 点提醒我交物业费",
    "请记住：老婆对芒果过敏",
    "我这周有哪些安排？",
    "家里人都有什么需要注意的？",
)

/** 从一条回复里取“话题标题”：首句去 markdown 符号，不超 60 字（R06 M7 B-11）。 */
private fun topicTitleOf(text: String): String {
    val line = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        .replace(Regex("[#*`>_-]"), "").trim()
    val cut = line.indexOfFirst { it in "。！？?" }
    val sentence = (if (cut >= 0) line.substring(0, cut) else line).trim()
    return sentence.take(60).ifBlank { line.take(60) }
}

@Composable
fun ConversationRoute(
    onBack: () -> Unit,
    onOpenConfirmations: () -> Unit,
    /** 点开“记忆已更新”那一行：跳到记忆页并把标题当搜索词 */
    onOpenMemory: (String) -> Unit = {},
    /** 顶栏「在哪里办」标记点哪里（需求 17.2） */
    onOpenEndpoint: () -> Unit = {},
    /** 建议讨论横幅「查看建议」：回到该对象的建议页（R06 M7 B-13） */
    onOpenAdvice: (kind: String, id: String?, title: String) -> Unit = { _, _, _ -> },
    onForward: (String, String) -> Unit = { _, _ -> },
    onOpenAgent: (String) -> Unit = {},
    viewModel: ChatViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ConversationScreen(
        state = state,
        onBack = onBack,
        onInput = viewModel::onInput,
        onSend = { viewModel.send() },
        onSuggestion = { viewModel.send(it) },
        onStop = viewModel::stop,
        onRetry = viewModel::retry,
        onReload = viewModel::load,
        onOpenConfirmations = {
            viewModel.dismissPendingHint()
            onOpenConfirmations()
        },
        onVoice = viewModel::sendVoice,
        onSpeak = viewModel::speak,
        onSpoken = viewModel::onSpoken,
        onUndoCard = viewModel::undoCard,
        onDecideCard = viewModel::decideCard,
        onUndoResult = viewModel::undoResult,
        onConfirmResult = viewModel::confirmResult,
        onChooseResult = viewModel::chooseResult,
        onCardAction = viewModel::cardAction,
        onCardDismiss = viewModel::cardDismiss,
        onCardUndo = viewModel::cardUndo,
        onOpenMemory = onOpenMemory,
        onAttach = viewModel::attach,
        onRemoveAttachment = viewModel::removeAttachment,
        onOpenEndpoint = onOpenEndpoint,
        onOpenAdvice = onOpenAdvice,
        onCycleBrain = viewModel::cycleBrain,
        roster = viewModel.roster,
        onConfirmSummary = viewModel::confirmSummary,
        onReviseSummary = viewModel::reviseSummary,
        onForward = onForward,
        onOpenAgent = onOpenAgent,
        onMention = { name -> viewModel.onInput(state.input.trimEnd().let { if (it.isEmpty()) "" else "$it " } + "@$name ") },
        onDiscuss = viewModel::discuss,
    )
}

@Composable
fun ConversationScreen(
    state: ChatUiState,
    onBack: () -> Unit,
    onInput: (String) -> Unit,
    onSend: () -> Unit,
    onSuggestion: (String) -> Unit,
    onStop: () -> Unit,
    onRetry: (ChatItem) -> Unit,
    onReload: () -> Unit,
    onOpenConfirmations: () -> Unit,
    onVoice: (String) -> Unit = onSuggestion,
    onSpeak: (String) -> Unit = {},
    onSpoken: () -> Unit = {},
    onUndoCard: (String, Int) -> Unit = { _, _ -> },
    onDecideCard: (String, Int, Boolean) -> Unit = { _, _, _ -> },
    /** 结果卡上的三个动作（需求 11.3、11.4） */
    onUndoResult: (String, String) -> Unit = { _, _ -> },
    onConfirmResult: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onChooseResult: (String, String, String) -> Unit = { _, _, _ -> },
    onOpenMemory: (String) -> Unit = {},
    onAttach: (android.graphics.Bitmap) -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    onOpenEndpoint: () -> Unit = {},
    /** 建议讨论横幅「查看建议」回调（R06 M7 B-13） */
    onOpenAdvice: (kind: String, id: String?, title: String) -> Unit = { _, _, _ -> },
    /** 呈现卡（R06 B-10）：按钮 / 收起 / 撤销，参数里的 Int 是卡在其动作里的下标 */
    onCardAction: (String, Int, Int) -> Unit = { _, _, _ -> },
    onCardDismiss: (String, Int) -> Unit = { _, _ -> },
    onCardUndo: (String, Int) -> Unit = { _, _ -> },
    onCycleBrain: () -> Unit = {},
    /** 智能体团队 */
    roster: com.hearth.core.data.team.AgentRoster? = null,
    onConfirmSummary: (String) -> Unit = {},
    onReviseSummary: (String) -> Unit = {},
    onForward: (String, String) -> Unit = { _, _ -> },
    onOpenAgent: (String) -> Unit = {},
    onMention: (String) -> Unit = {},
    onDiscuss: () -> Unit = {},
) {
    val listState = rememberLazyListState()
    val speaker = rememberSpeaker()
    // 朗读请求：语音对话中的新回复，或用户点了“朗读”
    LaunchedEffect(state.speakKey) {
        val key = state.speakKey ?: return@LaunchedEffect
        state.items.firstOrNull { it.key == key }?.text?.let(speaker::speak)
        onSpoken()
    }
    // 发送新消息时打断正在播放的朗读
    LaunchedEffect(state.sending) { if (state.sending) speaker.stop() }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val haptics = rememberHaptics()

    // 新消息或流式追加时滚动到底部（列表是倒序排列：index 0 即最新一条）
    val last = state.items.lastOrNull()
    LaunchedEffect(state.items.size, last?.text?.length, last?.tools?.size) {
        if (state.items.isNotEmpty()) listState.animateScrollToItem(0)
    }

    // 全屏阅读页：长回复点“查看更多”进入，左上 ✕ 关闭
    var reading by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf<String?>(null) }
    val readingText = reading?.let { key -> state.items.firstOrNull { it.key == key }?.text }
    if (readingText != null) {
        androidx.activity.compose.BackHandler { reading = null }
        ReaderPage(readingText, onClose = { reading = null })
        return
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            Column {
                if (state.threadKind != null) TeamHeader(state, onBack, onOpenAgent, onOpenEndpoint)
                else ConversationHeader(
                    state.title,
                    state.engineId?.let(::engineLabel),
                    onBack,
                    onOpenEndpoint,
                    hasTurn = state.items.isNotEmpty() || state.sending,
                    onDeviceAgent = state.localModel,
                    brainLabel = state.brainLabel,
                    onCycleBrain = onCycleBrain,
                )
                if (state.brainNotReady) {
                    Text(
                        "当前大脑还没就绪：去「设置 → 大脑与模型」下载模型，或换成云端模型。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs),
                    )
                }
                // R06 M7 B-13：从建议页带进来的讨论——顶部常驻「正在讨论：… · 第 N 版」，
                // 本轮 advice_publish 过后追加「建议已更新 · 查看」小卡。
                if (state.adviceKind != null) {
                    AdviceBanner(
                        title = state.adviceTitle.orEmpty(),
                        version = state.adviceVersion,
                        updated = state.adviceUpdated,
                        onView = {
                            onOpenAdvice(state.adviceKind.orEmpty(), state.adviceSubjectId, state.adviceTitle.orEmpty())
                        },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Column(Modifier.navigationBarsPadding().imePadding()) {
                AnimatedVisibility(
                    visible = state.pendingConfirmations > 0,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    PendingHint(state.pendingConfirmations, onOpenConfirmations)
                }
                if (state.readOnly) {
                    ArchivedBar(onChief = { onForward(com.hearth.core.data.team.AgentRoster.CHIEF, "") })
                    return@Column
                }
                if (state.isGroup && state.members.isNotEmpty()) MentionBar(state.members, onMention, canDiscuss = state.input.isNotBlank() && !state.sending, onDiscuss = onDiscuss)
                Composer(
                    value = state.input,
                    onValueChange = onInput,
                    sending = state.sending,
                    canSend = state.canSend,
                    onSend = {
                        haptics.tick()
                        onSend()
                    },
                    onStop = onStop,
                    onVoice = onVoice,
                    // 语音对话中不弹键盘；还在读记录时不算「空对话」（真机 20261101：每次打开智能体的会话都弹键盘，挡住消息）。
                    // 清空过的智能体私聊也不弹，免得挡住它的介绍和「可以这样跟我说」；点了一句、框里有字了再弹
                    autoFocus = !state.voiceMode && !state.loading && (state.input.isNotEmpty() || (state.items.isEmpty() && state.agent == null)),
                    attachments = state.attachments,
                    canAttach = state.canAttach,
                    onAttach = onAttach,
                    onRemoveAttachment = onRemoveAttachment,
                    listenTrigger = state.listenTrigger,
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            // 智能体私聊清空过：介绍它自己和「可以这样跟我说」（填进输入框）；通用的那几句建议只给老的单聊
            val emptyAgent = state.agent?.takeIf { state.items.isEmpty() }
            when {
                state.loading -> SkeletonList(rows = 3)
                state.loadError != null -> ErrorState(state.loadError.orEmpty(), onReload)
                emptyAgent != null -> AgentWelcome(emptyAgent, onPick = { s -> onInput(s.removeSuffix("…")) }, canStart = !state.readOnly)
                state.items.isEmpty() -> Suggestions(onSuggestion)
                else -> LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    contentPadding = PaddingValues(horizontal = Spacing.page, vertical = Spacing.md),
                    verticalArrangement = Arrangement.spacedBy(Spacing.lg, Alignment.Bottom),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    // 群聊里正在输入的（列表倒序：放在最前 = 显示在最下面）
                    if (state.typing.isNotEmpty() && roster != null) item(key = "typing") {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.animateItem()) {
                            state.typing.mapNotNull(roster::get).forEach { AgentAvatar(it, size = 22.dp) }
                            Text(state.typing.mapNotNull { roster.get(it)?.name }.joinToString("、") + " 正在输入…", style = MaterialTheme.typography.labelMedium, color = HearthTheme.glass.inkSoft)
                        }
                    }
                    items(state.items.asReversed(), key = { it.key }) { item ->
                        val copy = {
                            clipboard.setText(AnnotatedString(item.text))
                            scope.launch { snackbar.showSnackbar("已复制") }
                            Unit
                        }
                        val def = roster?.get(item.sender)
                        when {
                            item.kind == com.hearth.core.data.agent.MsgKind.SYSTEM -> SystemLine(item.text, Modifier.animateItem())
                            item.kind == com.hearth.core.data.agent.MsgKind.SUMMARY && item.summary != null -> Column(Modifier.animateItem()) {
                                SenderLine(def ?: roster?.chief, proactive = false)
                                SummaryCard(item.summary, busy = state.summaryBusy == item.key, onConfirm = { onConfirmSummary(item.key) }, onRevise = { onReviseSummary(item.key) })
                            }
                            item.role == MessageRole.User -> UserMessage(item.text, onLongPress = copy, modifier = Modifier.animateItem())
                            else -> Column(Modifier.animateItem()) {
                            // 群聊里每条带名字；私聊里主动发来的标一下
                            if (state.isGroup || item.kind == com.hearth.core.data.agent.MsgKind.PROACTIVE) SenderLine(def ?: state.agent, proactive = item.kind == com.hearth.core.data.agent.MsgKind.PROACTIVE)
                            AssistantMessage(
                                item,
                                onRead = { reading = item.key },
                                onRetry = { onRetry(item) },
                                onLongPress = copy,
                                onSpeak = { onSpeak(item.key) },
                                onUndo = { i -> onUndoCard(item.key, i) },
                                onDecide = { i, ok -> onDecideCard(item.key, i, ok) },
                                onUndoResult = { id -> onUndoResult(item.key, id) },
                                onConfirmResult = { id, ok -> onConfirmResult(item.key, id, ok) },
                                onChooseResult = { mid, opt -> onChooseResult(item.key, mid, opt) },
                                onOpenMemory = onOpenMemory,
                                onCardAction = { ci, ai -> onCardAction(item.key, ci, ai) },
                                onCardDismiss = { ci -> onCardDismiss(item.key, ci) },
                                onCardUndo = { ci -> onCardUndo(item.key, ci) },
                                // R06 M7 B-11：就这个话题问专家 → 建议页（kind=topic）
                                onAdviseTopic = { t -> onOpenAdvice("topic", null, t) },
                                showAdvice = !state.localModel,
                                // 只在最后一条回复下显示“接着问”，而且没在生成时
                                suggestions = if (item.key == last?.key && !state.sending) item.suggestions else emptyList(),
                                onSuggestion = onSuggestion,
                            )
                            // 点名了某位同事（大总管说「XX 更在行」、同事说「这件事找 XX」）：一点就把刚才那句话转过去
                            item.forward?.let { roster?.get(it) }?.let { target ->
                                val asked = state.items.getOrNull(state.items.indexOfFirst { it.key == item.key } - 1)?.takeIf { it.role == MessageRole.User }?.text.orEmpty()
                                ForwardChip(target, onClick = { onForward(target.id, asked) })
                            }
                            // 还没跟这位说过话：介绍下面给几句「可以这样说」，点了填进输入框（不直接发，免得记下假数据）
                            val agentNow = state.agent
                            if (agentNow != null && agentNow.starters.isNotEmpty() && item.key == last?.key && !state.sending && !state.readOnly &&
                                state.items.none { it.role == MessageRole.User }
                            ) {
                                StarterChips(agentNow, onPick = { s -> onInput(s.removeSuffix("…")) })
                            }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 智能体团队的顶栏：私聊是头像 + 名字 + 分管（点开资料卡）；群聊是群头像 + 群名（人数）+ 成员。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamHeader(state: ChatUiState, onBack: () -> Unit, onOpenAgent: (String) -> Unit, onOpenEndpoint: () -> Unit) {
    val g = HearthTheme.glass
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = Spacing.xs, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = g.ink)
        }
        val agent = state.agent
        Row(
            Modifier.weight(1f).let { m -> if (agent != null) m.combinedClickable(onClick = { onOpenAgent(agent.id) }) else m },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                agent != null -> AgentAvatar(agent, size = 34.dp)
                state.isGroup -> GroupAvatar(state.members, size = 34.dp)
            }
            Column {
                val title = if (state.isGroup) "${state.title}（${state.members.size}）" else state.title
                Text(title, style = MaterialTheme.typography.titleMedium, color = g.ink, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                val sub = when {
                    agent != null -> "分管" + agent.duty
                    state.isGroup -> state.members.joinToString("、") { it.name }
                    state.readOnly -> "升级前的对话 · 只能看"
                    else -> null
                }
                if (sub != null) Text(sub, style = MaterialTheme.typography.labelSmall, color = g.inkSoft, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
        // 访客没有家里的主机，点进「在哪里办」只会看到一排红色的「连不上」；标记只告知，不可点
        EndpointChip(view = com.hearth.core.ui.EndpointView(kind = "local"), onClick = onOpenEndpoint.takeUnless { com.hearth.core.ui.LocalSessionUi.current.let { it.guest || it.onDevice } })
    }
}

/** 归档的老会话：没有输入框，给一个去大总管那里接着聊的入口。 */
@Composable
private fun ArchivedBar(onChief: () -> Unit) {
    Surface(color = HearthTheme.glass.dock, shape = GlassShape.Dock, modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Row(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Text("这是升级前的老对话，只能看。", style = MaterialTheme.typography.bodyMedium, color = HearthTheme.glass.inkSoft, modifier = Modifier.weight(1f))
            TextButton(onClick = onChief) { Text("去找大总管") }
        }
    }
}

/** 群聊里 @ 人：一排成员名字，点一下插进输入框。 */
@Composable
private fun MentionBar(members: List<com.hearth.core.data.team.AgentDef>, onMention: (String) -> Unit, canDiscuss: Boolean = false, onDiscuss: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 讨论模式：拿主意的问题写在输入框里再点（几位各自想、互相补一句，大总管总结）
        Surface(onClick = onDiscuss, enabled = canDiscuss, shape = RoundedCornerShape(14.dp), color = HearthTheme.glass.cardStrong) {
            Text("讨论一下", style = MaterialTheme.typography.labelMedium, color = if (canDiscuss) HearthTheme.glass.accent else HearthTheme.glass.inkSoft, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
        }
        Text("@", style = MaterialTheme.typography.titleSmall, color = HearthTheme.glass.inkSoft)
        members.forEach { m ->
            Surface(onClick = { onMention(m.name) }, shape = RoundedCornerShape(14.dp), color = HearthTheme.glass.card) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    AgentAvatar(m, size = 18.dp)
                    Text(m.name, style = MaterialTheme.typography.labelMedium, color = HearthTheme.glass.ink)
                }
            }
        }
    }
}

/**
 * 对话页顶部：返回箭头 + 标题 + 引擎 + 「在哪里办」标记。
 * 主人必须随时看见这一轮是谁在处理（需求 17.2），点标记直达设置。
 */
@Composable
private fun ConversationHeader(title: String, engine: String?, onBack: () -> Unit, onOpenEndpoint: () -> Unit = {}, hasTurn: Boolean = false, onDeviceAgent: Boolean = false, brainLabel: String? = null, onCycleBrain: () -> Unit = {}) {
    val g = HearthTheme.glass
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = Spacing.xs, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = g.ink)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = g.ink, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (engine != null) Text(engine, style = MaterialTheme.typography.labelMedium, color = g.inkSoft)
        }
        // 换大脑 / 模型在「设置 → 大脑与模型」里（主人 20261031：不要放在聊天页，点一下就切换也容易误触）
        if (onDeviceAgent || com.hearth.core.ui.LocalSessionUi.current.let { it.guest || it.onDevice }) EndpointChip(view = com.hearth.core.ui.EndpointView(kind = "local"), onClick = onOpenEndpoint.takeUnless { com.hearth.core.ui.LocalSessionUi.current.let { it.guest || it.onDevice } })
        else EndpointChip(onClick = onOpenEndpoint, hasTurn = hasTurn)
    }
}

/**
 * 建议讨论横幅（R06 M7 B-13）：常驻在顶栏下方，写明「正在讨论：{标题} · 第 N 版」。
 * 本轮引擎调过 advice_publish 后，文案换为「建议已更新 · 查看」的高亮提示。
 * 整条可点，点了回到该对象的建议页。
 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun AdviceBanner(title: String, version: Int, updated: Boolean, onView: () -> Unit) {
    val g = HearthTheme.glass
    val label = com.hearth.core.ui.TextSanitizer.sanitize(title)
    Surface(
        color = if (updated) g.accent.copy(alpha = 0.14f) else g.card,
        shape = RoundedCornerShape(Spacing.md),
        border = androidx.compose.foundation.BorderStroke(1.dp, g.cardStroke),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.page, vertical = Spacing.xs)
            .clip(RoundedCornerShape(Spacing.md))
            .combinedClickable(onClick = onView),
    ) {
        Row(
            Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (updated) Icons.Rounded.TaskAlt else Icons.Rounded.Refresh,
                contentDescription = null,
                tint = if (updated) g.accentOn else g.accent,
                modifier = Modifier.size(18.dp),
            )
            Column(Modifier.weight(1f).padding(start = Spacing.sm)) {
                Text(
                    if (updated) "建议已更新" else "正在讨论：$label",
                    style = MaterialTheme.typography.bodyMedium,
                    color = g.ink,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                if (!updated) {
                    Text(
                        "第 ${version.coerceAtLeast(1)} 版 · 点上方查看完整建议",
                        style = MaterialTheme.typography.labelSmall,
                        color = g.inkSoft,
                    )
                }
            }
            Text("查看建议", style = MaterialTheme.typography.labelLarge, color = g.accent)
        }
    }
}

/**
 * 全屏阅读页：左上圆形 ✕，长文（含表格）在这里完整阅读。
 * 表格宽的时候整页可横向滚动，不挤压列宽。
 */
@Composable
private fun ReaderPage(text: String, onClose: () -> Unit) {
    val scroll = androidx.compose.foundation.rememberScrollState()
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Box(Modifier.padding(start = Spacing.page, top = Spacing.md, bottom = Spacing.xs)) {
            com.hearth.core.designsystem.component.RoundIconButton(Icons.Rounded.Close, "关闭", onClose)
        }
        Box(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(horizontal = Spacing.page, vertical = Spacing.sm)
                .navigationBarsPadding(),
        ) {
            // 不再在外层套 horizontalScroll：mikepenz 渲染器内部（围栏代码块等）已用 horizontalScroll，
            // 外层再套一层会形成「横向滚动嵌横向滚动」，内层被以无限宽测量 → 崩溃。表格/代码交给渲染器自身处理。
            MarkdownText(text, modifier = Modifier.fillMaxWidth())
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UserMessage(text: String, onLongPress: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            shape = GlassShape.Bubble,
            // 用户气泡：灰蓝（Today 的做法）
            color = if (HearthTheme.glass.dark) Color(0xFF3B4A63) else Color(0xFFB7C8DF),
            contentColor = HearthTheme.glass.ink,
            modifier = Modifier
                .widthIn(max = 320.dp)
                .combinedClickable(onClick = {}, onLongClick = onLongPress, onLongClickLabel = "复制"),
        ) {
            Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AssistantMessage(
    item: ChatItem,
    onRead: () -> Unit,
    onRetry: () -> Unit,
    onLongPress: () -> Unit,
    onSpeak: () -> Unit,
    onUndo: (Int) -> Unit = {},
    onDecide: (Int, Boolean) -> Unit = { _, _ -> },
    onUndoResult: (String) -> Unit = {},
    onConfirmResult: (String, Boolean) -> Unit = { _, _ -> },
    onChooseResult: (String, String) -> Unit = { _, _ -> },
    onOpenMemory: (String) -> Unit = {},
    suggestions: List<String> = emptyList(),
    onSuggestion: (String) -> Unit = {},
    onCardAction: (Int, Int) -> Unit = { _, _ -> },
    onCardDismiss: (Int) -> Unit = {},
    onCardUndo: (Int) -> Unit = {},
    /** R06 M7 B-11：就这条回复的话题问专家（kind=topic，title 取首句 ≤ 60 字） */
    onAdviseTopic: (String) -> Unit = {},
    /** 专家建议要家里的 Hearth；端侧管家模式不显示这个入口，免得点进去是报错 */
    showAdvice: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // 结果卡是主展示位：已经出现在卡里的事，下面的动作卡不再重复一遍（按日志 ID / 待确认编号去重）
    val dedup = item.resultCard?.let { dedupeDone(it, item.cards.map { c -> c.card }) }
    val shownCards = keepVisibleActions(item.cards, { actionKey(it.card) }, dedup?.hiddenActions ?: emptySet())
    val thinking = toolSummary(item.tools.map { it.name })
    Column(
        modifier
            .fillMaxWidth()
            .animateContentSize()
            .combinedClickable(onClick = {}, onLongClick = onLongPress, onLongClickLabel = "复制")
            // 流式过程中不逐字播报，结束后再整体朗读
            .semantics { if (!item.streaming) liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        // 正在生成时逐个显示工具小胶囊（看得到进展）；结束后收成一条「已思考 · …」，点开看清单
        if (item.streaming && item.tools.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item.tools.forEach { ToolChip(it) }
            }
        }
        // 正文和出处分开：出处（「—— 参考：…」）不进正文，收到下面那行精简说明里
        val (body, refs) = splitRefs(item.text)
        when {
            body.isNotEmpty() -> {
                // 助手回复是白色大圆角卡；太长的折叠，底部“查看更多”打开全屏阅读页
                val fold = shouldFold(body, item.streaming)
                Surface(
                    shape = GlassShape.Card,
                    color = HearthTheme.glass.cardStrong,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            MarkdownText(if (fold) foldedPreview(body) else body, modifier = Modifier.weight(1f, fill = false))
                            if (item.streaming) StreamingCursor()
                        }
                        if (fold) {
                            TextButton(onClick = onRead, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)) {
                                Text("查看更多", style = MaterialTheme.typography.labelLarge, color = HearthTheme.glass.accent)
                            }
                        }
                    }
                }
            }
            item.streaming -> ThinkingDots()
        }
        item.resultCard?.let { card ->
            if (shouldRender(card)) {
                ResultCardView(
                    card = card,
                    states = item.cardStates,
                    busyKey = item.cardBusy,
                    onUndo = onUndoResult,
                    onConfirm = onConfirmResult,
                    onChoose = onChooseResult,
                    onOpenMemory = onOpenMemory,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        // 精简说明：办成的事已在上面逐行列出；这里只补一行“查了什么 · 出处”，没有就不显示
        if (!item.streaming) {
            val wrote = item.resultCard?.done?.isNotEmpty() == true
            val line = listOfNotNull(thinking.takeIf { it.isNotEmpty() && !wrote }, refs).joinToString(" · ")
            if (line.isNotEmpty()) {
                Text(
                    line,
                    style = MaterialTheme.typography.labelSmall,
                    color = HearthTheme.glass.inkSoft,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                )
            }
        }
        ActionCards(shownCards.map { it.second }, onUndo = { i -> shownCards.getOrNull(i)?.let { onUndo(it.first) } }, onDecide = { i, ok -> shownCards.getOrNull(i)?.let { onDecide(it.first, ok) } }, modifier = Modifier.padding(top = 4.dp))
        // 呈现卡（R06 B-6/B-8）：气泡下方逐张渲染，收起的不画
        item.presentedCards.forEachIndexed { ci, pc ->
            if (!pc.dismissed) {
                com.hearth.core.ui.CardView(
                    card = pc.card,
                    resultText = pc.result,
                    busy = pc.busy,
                    undoAvailable = pc.undoJournalId != null,
                    onAction = { ai -> onCardAction(ci, ai) },
                    onUndo = { onCardUndo(ci) },
                    onDismiss = { onCardDismiss(ci) },
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
        // 「记忆已更新：xxx ›」（需求 11.2）：本轮写过记忆就给一行入口，点了去记忆页看
        memoryUpdates(item.cards.map { it.card }, item.resultCard).forEach { title ->
            MemoryUpdatedRow(title, onOpen = { onOpenMemory(title) })
        }
        if (!item.streaming && item.error == null && item.text.isNotBlank()) {
            TextButton(onClick = onSpeak, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text("朗读", style = MaterialTheme.typography.labelMedium)
            }
            // R06 M7 B-11：长按之外的显式入口——就这个话题听听专家建议（取首句 ≤ 60 字）
            if (showAdvice) TextButton(onClick = { onAdviseTopic(topicTitleOf(item.text)) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Icon(Icons.Rounded.AutoAwesome, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text("听听专家建议", style = MaterialTheme.typography.labelMedium)
            }
        }
        SuggestionChips(suggestions, onPick = onSuggestion, modifier = Modifier.padding(top = 2.dp))
        if (item.error != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                Text(item.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f, fill = false))
                if (item.retryable && item.retryInput != null) {
                    TextButton(onClick = onRetry) {
                        Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("重试")
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolChip(step: ToolStep) {
    val p = ToolPresentations.of(step.name)
    AnimatedVisibility(visible = true, enter = slideInHorizontally { -it / 3 } + fadeIn() + scaleIn(initialScale = 0.9f)) {
        Surface(shape = HearthShape.Chip, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (step.done) {
                    Icon(Icons.Rounded.Check, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(14.dp))
                } else {
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                }
                Icon(p.icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                Text(
                    if (step.done) p.done else p.running,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 流式回复末尾的呼吸光标。 */
@Composable
private fun StreamingCursor() {
    val t = rememberInfiniteTransition(label = "cursor")
    val alpha by t.animateFloat(0.25f, 1f, infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "cursorAlpha")
    Box(
        Modifier
            .padding(start = 3.dp, bottom = 6.dp)
            .size(width = 9.dp, height = 16.dp)
            .alpha(alpha)
            .background(MaterialTheme.colorScheme.primary, RoundedCorner),
    )
}

private val RoundedCorner = RoundedCornerShape(3.dp)

/** 还没有文字时的“思考中”：三个依次起伏的点。 */
@Composable
private fun ThinkingDots() {
    val t = rememberInfiniteTransition(label = "dots")
    Row(
        Modifier.padding(vertical = 10.dp).semantics { contentDescription = "正在思考" },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        repeat(3) { i ->
            val a by t.animateFloat(
                initialValue = 0.2f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(600, delayMillis = i * 180), RepeatMode.Reverse),
                label = "dot$i",
            )
            Box(Modifier.size(8.dp).alpha(a).background(MaterialTheme.colorScheme.primary, CircleShape))
        }
    }
}

@Composable
private fun Suggestions(onSuggestion: (String) -> Unit) {
    // 键盘弹起后可用高度变矮：居中的内容会被输入条压住（真机上最后一条只剩一道白边）。
    // 高度够就居中，不够就从上到下排并且可以滚。
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = Spacing.page, vertical = Spacing.md),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HearthFlame(size = 56.dp)
        Spacer(Modifier.size(Spacing.md))
        Text("想让我帮你做点什么？", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.size(Spacing.xs))
        Text(
            "点麦克风直接说也行，我会读给你听",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(Spacing.xl))
        SUGGESTIONS.forEach { s ->
            Surface(
                onClick = { onSuggestion(s) },
                shape = GlassShape.Tile,
                color = HearthTheme.glass.card,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            ) {
                Row(Modifier.padding(horizontal = Spacing.md, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(s, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
    }
}

/** 家里连不上时给的一行实话：话发得出去，但这条不存档到家里（docs/rounds/R05.md W13.8）。 */

@Composable
private fun PendingHint(count: Int, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = com.hearth.core.designsystem.theme.GlassTheme.tone(com.hearth.core.designsystem.theme.Tone.Orange).container,
        contentColor = com.hearth.core.designsystem.theme.GlassTheme.tone(com.hearth.core.designsystem.theme.Tone.Orange).content,
        shape = GlassShape.Pill,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.page, vertical = Spacing.xs),
    ) {
        Row(Modifier.padding(horizontal = Spacing.md, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.TaskAlt, null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.size(Spacing.sm))
            Text("有 $count 项操作等你确认", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun Composer(
    value: String,
    onValueChange: (String) -> Unit,
    sending: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onVoice: (String) -> Unit,
    autoFocus: Boolean,
    attachments: List<Attachment> = emptyList(),
    canAttach: Boolean = false,
    onAttach: (android.graphics.Bitmap) -> Unit = {},
    onRemoveAttachment: (String) -> Unit = {},
    listenTrigger: Int = 0,
) {
    val focus = remember { FocusRequester() }
    // 输入框自己记着光标。外面改了字（点了「可以这样跟我说」、@ 了谁、发出去清空）就把光标放到最后：
    // 只传字的 TextField 会留着旧光标，空框里填进「快递到驿站了，取件码」，光标停在最前面，接着写就写到了句首。
    var field by remember { androidx.compose.runtime.mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val shown = if (field.text == value) field else TextFieldValue(value, TextRange(value.length))
    val context = androidx.compose.ui.platform.LocalContext.current
    // 按住说话失败时的一句说明（没权限 / 没听清），显示在输入条上方
    var talkHint by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf<String?>(null) }
    LaunchedEffect(autoFocus) { if (autoFocus) runCatching { focus.requestFocus() } }
    // 系统照片选择器：不需要存储权限
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                    d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    // 大图先在解码时缩小，避免内存暴涨
                    val scale = 2000f / maxOf(info.size.width, info.size.height)
                    if (scale < 1f) d.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
                }
            } else {
                @Suppress("DEPRECATION")
                android.provider.MediaStore.Images.Media.getBitmap(context.contentResolver, uri)
            }
        }.getOrNull()?.let(onAttach)
    }
    // 输入条：悬浮的白色大圆角胶囊（“+ 点击输入或按住说话… 🎤”），不再是贴底的整行色块
    Surface(
        color = HearthTheme.glass.dock,
        shape = GlassShape.Dock,
        border = androidx.compose.foundation.BorderStroke(1.dp, HearthTheme.glass.cardStroke),
        shadowElevation = 3.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Column {
        if (attachments.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(start = Spacing.md, end = Spacing.md, top = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                attachments.forEach { a ->
                    Box {
                        androidx.compose.foundation.Image(
                            bitmap = a.thumbnail.asImageBitmap(),
                            contentDescription = "待发送的图片",
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)),
                        )
                        Surface(
                            onClick = { onRemoveAttachment(a.id) },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.8f),
                            modifier = Modifier.align(Alignment.TopEnd).padding(2.dp).size(22.dp),
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "移除这张图片", tint = MaterialTheme.colorScheme.inverseOnSurface, modifier = Modifier.padding(3.dp))
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            TextField(
                value = shown,
                onValueChange = { v ->
                    field = v
                    if (v.text != value) onValueChange(v.text)
                },
                // 一行放得下：三个按钮占了宽度，长提示会折成两行把输入条撑高（走查截图里「按住说 / 话…」）
                placeholder = { Text("说点什么…", color = HearthTheme.glass.inkSoft, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                shape = GlassShape.Dock,
                maxLines = 6,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.weight(1f).heightIn(min = 52.dp).focusRequester(focus),
            )
            // 附图（docs/BENCHMARK.md T4）：票据、通知截图、照片直接问
            if (!sending && canAttach) {
                androidx.compose.material3.IconButton(
                    onClick = { picker.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    modifier = Modifier.size(52.dp),
                ) { Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = "附一张图片") }
            }
            // 语音对话：输入框为空且没在生成时显示；说完直接发送，回复会自动朗读
            if (!sending && value.isBlank() && attachments.isEmpty()) {
                if (listenTrigger > 0) {
                    // 连续语音对话：走系统全屏识别页（它会自动再听一次）
                    VoiceInputButton(onResult = onVoice, modifier = Modifier.size(52.dp), listenTrigger = listenTrigger)
                } else {
                    // 平时：按住说话，松开就发，上滑取消（需求 11.5）
                    HoldToTalkButton(onResult = onVoice, modifier = Modifier.size(52.dp), onHint = { talkHint = it })
                }
            }
            if (sending) {
                FilledIconButton(
                    onClick = onStop,
                    modifier = Modifier.size(52.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                ) { Icon(Icons.Rounded.Stop, contentDescription = "停止") }
            } else {
                FilledIconButton(onClick = onSend, enabled = canSend, modifier = Modifier.size(52.dp)) {
                    Icon(Icons.Rounded.ArrowUpward, contentDescription = "发送")
                }
            }
        }
        // 识别不成时如实说一句，不默默吞掉
        talkHint?.let { h ->
            Text(
                text = h,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = Spacing.md, end = Spacing.md, bottom = Spacing.xs),
            )
        }
        }
    }
}



/**
 * 把回答末尾程序拼的出处（「—— 参考：日记 2026-10-07；笔记 2026-10-17」）从正文里拆出来，
 * 返回 (正文, 精简出处如「日记 10-07、笔记 10-17」)。没有出处时第二项为 null。纯函数，可单测。
 */
internal fun splitRefs(text: String): Pair<String, String?> {
    val i = text.lastIndexOf("—— 参考：")
    if (i < 0) return text to null
    val body = text.substring(0, i).trimEnd()
    val refs = text.substring(i + "—— 参考：".length).trim()
        .split('；', ';').map { it.trim() }.filter { it.isNotEmpty() }
        .map { it.replace(Regex("20\\d{2}-(\\d{2}-\\d{2})"), "$1") }
        .distinct().take(3)
    return body to refs.takeIf { it.isNotEmpty() }?.joinToString("、")
}
