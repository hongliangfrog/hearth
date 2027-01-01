package com.hearth.feature.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.hearth.core.data.agent.DeviceAgent
import com.hearth.core.data.agent.PhoneHarness
import com.hearth.core.data.prefs.AppPreferences
import com.hearth.core.data.repository.ChatRepository
import com.hearth.core.data.repository.InboxRepository
import com.hearth.core.model.EngineEvent
import com.hearth.core.model.HearthException
import com.hearth.core.model.MessageRole
import com.hearth.core.model.MessageStatus
import com.hearth.core.model.ResultCardDto
import com.hearth.core.ui.PresentedCard
import com.hearth.core.ui.afterAction
import com.hearth.core.ui.afterUndo
import com.hearth.core.ui.kindName
import com.hearth.core.ui.onStart
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/** 对话中的工具调用状态。 */
data class ToolStep(val id: String, val name: String, val done: Boolean)

/** 界面上的一条消息。正在生成的助手消息 streaming = true。 */
data class ChatItem(
    val key: String,
    val role: MessageRole,
    val text: String,
    val tools: List<ToolStep> = emptyList(),
    val streaming: Boolean = false,
    val error: String? = null,
    val retryable: Boolean = false,
    /** 失败时可以重发的用户输入 */
    val retryInput: String? = null,
    /** 管家做成的事（V2 动作卡片） */
    val cards: List<CardState> = emptyList(),
    /** 本轮结果卡（需求 11.3）：服务端在 done 之前发来；旧服务端为 null */
    val resultCard: ResultCardDto? = null,
    /** 结果卡里条目的处理结果：doneKey / decideKey → 文案（“已撤销”“已确认”） */
    val cardStates: Map<String, String> = emptyMap(),
    /** 正在处理的那一行 */
    val cardBusy: String? = null,
    /** “接着问”建议，只在最后一条回复上显示 */
    val suggestions: List<String> = emptyList(),
    /** 呈现卡（R06 M3/B-6）：引擎 card_present 随流下发；一条消息可挂多张 */
    val presentedCards: List<PresentedCard> = emptyList(),
    /** 智能体团队：哪位智能体说的（群聊里每条不同） */
    val sender: String? = null,
    /** text / proactive / summary / system（com.hearth.core.data.agent.MsgKind） */
    val kind: String = "text",
    /** 群聊小结卡 */
    val summary: com.hearth.core.data.team.SummaryMeta? = null,
    /** 大总管说某位同事更在行：「转给 XX」 */
    val forward: String? = null,
)

/** 卡片在界面上的状态：撤销 / 确认之后变灰并说明结果。 */
data class CardState(
    val card: com.hearth.core.model.ActionCard,
    /** null 未处理；否则为处理结果文案（“已撤销”“已确认”“已拒绝”） */
    val resolved: String? = null,
    val busy: Boolean = false,
)

data class ChatUiState(
    val conversationId: String? = null,
    val engineId: String? = null,
    val title: String = "新对话",
    val items: List<ChatItem> = emptyList(),
    val input: String = "",
    val loading: Boolean = true,
    val sending: Boolean = false,
    val loadError: String? = null,
    /** 本轮结束后新出现的待确认数量 */
    val pendingConfirmations: Int = 0,
    /** 手机上的智能体使用 DeepSeek Harness（Termux）而不是 App 内置循环 */
    val harness: Boolean = false,
    /** 语音对话：说完即发送，回复完成后自动朗读 */
    val voiceMode: Boolean = false,
    /** 需要朗读的回复（界面读完后调用 onSpoken 清除） */
    val speakKey: String? = null,
    /** 待发送的附图（docs/BENCHMARK.md T4） */
    val attachments: List<Attachment> = emptyList(),
    /** 递增时自动开始听（系统助手入口；连续语音对话朗读完后） */
    val listenTrigger: Int = 0,
    /**
     * 家里连不上、这条「手机直连云端」的会话只建在本机：发得出去，但不会出现在家里的列表里。
     * 界面必须写明这一点，不能假装已存档（docs/rounds/R05.md W13.8）。
     */
    val localOnly: Boolean = false,
    /**
     * 专家建议讨论横幅（R06 M7 B-13）：从建议页带进来的绑定对象。adviceKind 为空则不显示。
     * adviceUpdated：本轮引擎调过 advice_publish，在气泡下提示「建议已更新 · 查看」。
     */
    val adviceKind: String? = null,
    val adviceSubjectId: String? = null,
    val adviceTitle: String? = null,
    val adviceVersion: Int = 0,
    val adviceUpdated: Boolean = false,
    /** 端侧管家打开：这条对话由手机本机模型回答，支持附图（docs/shengji/ONDEVICE_VL_RAG_AGENT.md） */
    val localModel: Boolean = false,
    /** 当前大脑的名字（本机 2B / 本机 4B / 云端 xxx），顶栏小标签显示，点一下切换（ODA M3-10） */
    val brainLabel: String? = null,
    /** 本机大脑选了但模型还没就绪：对话页给出明确提示，不让主人发了没反应 */
    val brainNotReady: Boolean = false,
    /** 智能体团队（docs/AGENT_TEAM_DESIGN.md）：agent 私聊 / group 群聊 / topic 归档的老会话 */
    val threadKind: String? = null,
    val agent: com.hearth.core.data.team.AgentDef? = null,
    val members: List<com.hearth.core.data.team.AgentDef> = emptyList(),
    /** 归档的老会话只能看 */
    val readOnly: Boolean = false,
    /** 群聊里正在输入的智能体 */
    val typing: List<String> = emptyList(),
    /** 正在处理的小结卡 */
    val summaryBusy: String? = null,
) {
    val isGroup: Boolean get() = threadKind == com.hearth.core.data.agent.ThreadKind.GROUP
    /** 手机上运行智能体的会话（引擎 device） */
    val onDevice: Boolean get() = engineId == DEVICE_ENGINE

    val canSend: Boolean get() = (input.isNotBlank() || attachments.isNotEmpty()) && !sending && conversationId != null && !readOnly

    /** 手机直连云端、手机上的 DeepSeek Harness 暂不支持附图（图片需要家里的视觉转写） */
    val canAttach: Boolean get() = (!onDevice || (localModel && !harness)) && attachments.size < 3 && !isGroup && !readOnly
}

/** 一张待发送的附图：压缩后的 JPEG（base64）与缩略图。 */
data class Attachment(val id: String, val base64: String, val thumbnail: android.graphics.Bitmap)

/**
 * 家里建会话失败时，这条「手机直连云端」的对话要不要在本机自己开一条。
 *
 * 三个条件缺一个就不兜底（宁可让主人看到原来的报错，也不静默换路）：
 * 直连云端那一路（它本来不过家里）、不是 DeepSeek Harness（那条依赖手机上的 Termux，
 * 降级成千问会「说的和做的不一样」）、失败原因是连不上而不是家里拒了。
 */
internal fun shouldOpenLocalDeviceChat(onDeviceRoute: Boolean, harness: Boolean, error: Throwable): Boolean =
    onDeviceRoute && !harness && error is HearthException && error.isNetwork

/** 与 Hearth 的 DEVICE_ENGINE_ID 一致 */
const val DEVICE_ENGINE = "device"

@HiltViewModel
class ChatViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val chat: ChatRepository,
    private val inbox: InboxRepository,
    private val deviceAgent: DeviceAgent,
    private val phoneHarness: PhoneHarness,
    private val prefs: AppPreferences,
    private val butler: com.hearth.core.data.repository.ButlerRepository,
    private val router: com.hearth.core.data.agent.DeviceModelRouter,
    private val cloudModels: com.hearth.core.data.agent.CloudModelStore,
    private val usageReporter: com.hearth.core.data.agent.DeviceUsageReporter,
    private val onDeviceLlm: com.hearth.core.data.ondevice.OnDeviceLlmHolder,
    private val session: com.hearth.core.data.session.SessionStore,
    private val endpoints: com.hearth.core.data.endpoint.EndpointSwitch,
    private val offline: com.hearth.core.data.offline.OfflineQuickRecord,
    private val localAgent: com.hearth.core.data.agent.LocalAgent,
    private val localChats: com.hearth.core.data.agent.LocalChatStore,
    private val onDevicePrefs: com.hearth.core.data.ondevice.OnDevicePrefs,
    private val modelPacks: com.hearth.core.data.ondevice.ModelPackStore,
    private val teamHub: com.hearth.core.data.team.TeamHub,
    val roster: com.hearth.core.data.team.AgentRoster,
    private val groupHost: com.hearth.core.data.team.GroupHost,
    private val registry: com.hearth.core.data.brain.ToolRegistry,
) : ViewModel() {
    private val route = savedStateHandle.toRoute<ConversationDestination>()
    private val _state = MutableStateFlow(
        ChatUiState(
            input = route.prefill.orEmpty(),
            voiceMode = route.listen,
            listenTrigger = if (route.listen) 1 else 0,
            adviceKind = route.adviceKind,
            adviceSubjectId = route.adviceSubjectId,
            adviceTitle = route.adviceTitle,
            adviceVersion = route.adviceVersion,
        ),
    )
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var sendJob: Job? = null
    private var knownPending: Set<String> = emptySet()

    init {
        load()
    }

    /** 刷新顶栏的大脑标签与就绪状态。 */
    private suspend fun refreshBrain() {
        val s = onDevicePrefs.current()
        val pack = com.hearth.core.data.ondevice.MODEL_PACKS.firstOrNull { it.id == s.chatPack }
        val (label, ready) = when (s.brain) {
            com.hearth.core.data.ondevice.BRAIN_CLOUD -> ("云端 " + cloudModels.current().model.take(14)) to cloudModels.current().usable
            com.hearth.core.data.ondevice.BRAIN_HOME -> "家里" to true
            else -> ((if (s.chatPack == com.hearth.core.data.ondevice.PACK_4B) "本机 4B" else "本机 2B")) to (pack != null && modelPacks.state.value.ready(pack))
        }
        _state.update { it.copy(brainLabel = label, brainNotReady = !ready) }
    }

    /** 点顶栏标签换大脑：本机 2B → 本机 4B（已下载）→ 云端（已配置）→ 本机 2B。 */
    fun cycleBrain() {
        viewModelScope.launch {
            val s = onDevicePrefs.current()
            val packs = com.hearth.core.data.ondevice.MODEL_PACKS
            val p2 = packs.firstOrNull { it.id == com.hearth.core.data.ondevice.PACK_2B }
            val p4 = packs.firstOrNull { it.id == com.hearth.core.data.ondevice.PACK_4B }
            val ready = modelPacks.state.value
            when {
                s.brain == com.hearth.core.data.ondevice.BRAIN_DEVICE && s.chatPack == com.hearth.core.data.ondevice.PACK_2B && p4 != null && ready.ready(p4) ->
                    onDevicePrefs.setChatPack(com.hearth.core.data.ondevice.PACK_4B)
                s.brain == com.hearth.core.data.ondevice.BRAIN_DEVICE && cloudModels.current().usable -> onDevicePrefs.setBrain(com.hearth.core.data.ondevice.BRAIN_CLOUD)
                s.brain == com.hearth.core.data.ondevice.BRAIN_CLOUD -> {
                    onDevicePrefs.setChatPack(com.hearth.core.data.ondevice.PACK_2B)
                    onDevicePrefs.setBrain(com.hearth.core.data.ondevice.BRAIN_DEVICE)
                }
                else -> if (p2 != null) onDevicePrefs.setChatPack(com.hearth.core.data.ondevice.PACK_2B)
            }
            refreshBrain()
        }
    }

    fun load() {
        _state.update { it.copy(loading = true, loadError = null) }
        viewModelScope.launch {
            knownPending = inbox.pending().getOrNull()?.map { it.id }?.toSet() ?: emptySet()
            val local = localAgent.enabled()
            _state.update { it.copy(localModel = local) }
            refreshBrain()
            val id = route.conversationId
            // 访客模式（未配对）：会话完全在本机，不碰家里的主机；
            // 发送走 DeviceAgent 内置云端直连（出厂默认：千问 qwen3.8-flash 按量付费）。
            // 端侧管家：会话只在本机，读写都走 LocalChatStore，不碰家里的主机
            if (local && !route.harness) {
                // 智能体团队：没指定会话（新对话、语音入口、分享过来的话）都进大总管的会话
                runCatching { teamHub.ensureThreads() }
                val cid = id ?: roster.chief.threadId
                val th = localChats.thread(cid)
                val kind = th?.kind ?: com.hearth.core.data.agent.LocalChatStore.kindOfId(cid)
                val who = roster.ofThread(cid)
                val saved = localChats.messagesFull(cid)
                runCatching { localChats.markRead(cid) }
                teamHub.openConversation = cid
                _state.update { s ->
                    s.copy(
                        conversationId = cid,
                        engineId = DEVICE_ENGINE,
                        loading = false,
                        harness = false,
                        localOnly = true,
                        threadKind = kind,
                        agent = who,
                        members = th?.members.orEmpty().mapNotNull(roster::get),
                        readOnly = kind == com.hearth.core.data.agent.ThreadKind.TOPIC,
                        title = who?.name ?: th?.title ?: s.title,
                        items = saved.map(::itemOf),
                    )
                }
                queuedVoice?.let {
                    queuedVoice = null
                    send(it, fromInput = false)
                }
                // 「转给 XX」：打开同事的会话就把那句话发过去
                if (route.autoSend && !route.prefill.isNullOrBlank() && _state.value.items.none { it.role == MessageRole.User && it.text == route.prefill }) send()
                return@launch
            }
            if (session.current() == null) {
                _state.update {
                    it.copy(
                        conversationId = id ?: UUID.randomUUID().toString(),
                        engineId = DEVICE_ENGINE,
                        loading = false,
                        harness = false,
                    )
                }
                queuedVoice?.let {
                    queuedVoice = null
                    send(it, fromInput = false)
                }
                return@launch
            }
            if (id == null) {
                (if (route.onDevice || (local && !route.harness)) chat.createDevice() else chat.create())
                    .onSuccess { c ->
                        if (route.harness) prefs.markHarnessConversation(c.id)
                        _state.update { it.copy(conversationId = c.id, engineId = c.engineId, loading = false, harness = route.harness) }
                        queuedVoice?.let {
                            queuedVoice = null
                            send(it, fromInput = false)
                        }
                    }
                    .onFailure { e ->
                        if (shouldOpenLocalDeviceChat(route.onDevice || local, route.harness, e)) {
                            // 家里没跑：不能拦主人说话。按访客模式那样在本机开一条（同一函数 139–153 行），
                            // send() 里 onDevice 那一路本来就不调端点、不发家里，路径是自洽的。
                            _state.update {
                                it.copy(
                                    conversationId = UUID.randomUUID().toString(),
                                    engineId = DEVICE_ENGINE,
                                    loading = false,
                                    harness = false,
                                    localOnly = true,
                                )
                            }
                            queuedVoice?.let {
                                queuedVoice = null
                                send(it, fromInput = false)
                            }
                        } else {
                            _state.update { it.copy(loading = false, loadError = e.message) }
                        }
                    }
                return@launch
            }
            val conversation = chat.conversations().getOrNull()?.firstOrNull { it.id == id }
            val harness = prefs.isHarnessConversation(id)
            chat.messages(id)
                .onSuccess { messages ->
                    _state.update { s ->
                        s.copy(
                            conversationId = id,
                            engineId = conversation?.engineId,
                            harness = harness,
                            title = conversation?.title ?: "对话",
                            loading = false,
                            items = messages.map { m ->
                                ChatItem(
                                    key = m.id,
                                    role = m.role,
                                    text = m.content,
                                    error = when (m.status) {
                                        MessageStatus.Error -> "这条回复没有完成"
                                        MessageStatus.Cancelled -> "已停止"
                                        MessageStatus.Complete -> null
                                    },
                                )
                            },
                        )
                    }
                }
                .onFailure { e -> _state.update { it.copy(loading = false, loadError = e.message) } }
        }
    }

    /** 库里的一条 → 界面上的一条。 */
    private fun itemOf(m: com.hearth.core.data.agent.ChatMsg): ChatItem = ChatItem(
        key = m.id,
        role = if (m.role == "user") MessageRole.User else MessageRole.Assistant,
        text = m.content,
        error = when (m.status) {
            "error" -> "这条回复没有完成"
            "cancelled" -> "已停止"
            else -> null
        },
        sender = m.sender,
        kind = m.kind,
        summary = if (m.kind == com.hearth.core.data.agent.MsgKind.SUMMARY) com.hearth.core.data.team.GroupRules.decode(m.meta) else null,
    )

    /** 群聊的一轮（GroupHost）：谁说话、每人一条、最后小结。消息说完一条出一条，不逐字。 */
    /** 讨论模式：输入框里的问题让几位各自想、互相补一句，大总管总结（设计第 7 节）。 */
    fun discuss() {
        val q = _state.value.input.trim()
        if (q.isEmpty() || _state.value.sending || !_state.value.isGroup) return
        sendGroup(q, fromInput = true, discuss = true)
    }

    private fun sendGroup(content: String, fromInput: Boolean, discuss: Boolean = false) {
        val cid = _state.value.conversationId ?: return
        _state.update { s ->
            s.copy(
                input = if (fromInput) "" else s.input,
                sending = true,
                items = s.items + ChatItem(key = UUID.randomUUID().toString(), role = MessageRole.User, text = if (discuss) "（讨论一下）$content" else content),
            )
        }
        sendJob = viewModelScope.launch {
            try {
                (if (discuss) groupHost.discuss(cid, content) else groupHost.send(cid, content)).collect { e ->
                    when (e) {
                        is com.hearth.core.data.team.GroupEvent.Typing -> _state.update { it.copy(typing = (it.typing + e.agents).distinct()) }
                        is com.hearth.core.data.team.GroupEvent.Message -> _state.update { s -> s.copy(typing = s.typing.filterNot { it == e.msg.sender }, items = s.items + itemOf(e.msg)) }
                        is com.hearth.core.data.team.GroupEvent.Summary -> _state.update { s -> s.copy(items = s.items + itemOf(e.msg)) }
                        is com.hearth.core.data.team.GroupEvent.Failed -> _state.update { s ->
                            s.copy(typing = s.typing.filterNot { it == e.agentId }, items = s.items + ChatItem(key = UUID.randomUUID().toString(), role = MessageRole.Assistant, text = "", sender = e.agentId, error = e.error))
                        }
                        is com.hearth.core.data.team.GroupEvent.Quiet -> _state.update { s -> s.copy(typing = s.typing.filterNot { it == e.agentId }) }
                        com.hearth.core.data.team.GroupEvent.Silent, com.hearth.core.data.team.GroupEvent.Done -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { s -> s.copy(items = s.items + ChatItem(key = UUID.randomUUID().toString(), role = MessageRole.Assistant, text = "", error = e.message ?: "群里这一轮没完成", retryable = true, retryInput = content)) }
            } finally {
                _state.update { it.copy(sending = false, typing = emptyList()) }
                runCatching { localChats.markRead(cid) }
            }
        }
    }

    /** 小结卡「确认」：逐条执行提议，结果写回卡片。 */
    fun confirmSummary(key: String) = summaryAction(key) { groupHost.confirm(key) }

    /** 小结卡「改一下」：这批先不办，输入框里起个头让主人说改什么。 */
    fun reviseSummary(key: String) {
        summaryAction(key) { groupHost.revise(key) }
        if (_state.value.input.isBlank()) onInput("改一下：")
    }

    private fun summaryAction(key: String, block: suspend () -> com.hearth.core.data.team.SummaryMeta?) {
        if (_state.value.summaryBusy != null) return
        _state.update { it.copy(summaryBusy = key) }
        viewModelScope.launch {
            val meta = runCatching { block() }.getOrNull()
            _state.update { s -> s.copy(summaryBusy = null, items = s.items.map { if (it.key == key && meta != null) it.copy(summary = meta) else it }) }
        }
    }

    /** 大总管的回答里点名了某位同事（「这个健康营养师更在行」）：在这条下面给「转给 XX」。 */
    private fun markForward(key: String) {
        // 大总管点名同事、同事说「这件事找 XX」：回答下面出「转给 XX 问问」
        val self = _state.value.agent ?: return
        val item = _state.value.items.firstOrNull { it.key == key } ?: return
        val target = roster.onDuty().firstOrNull { it.id != self.id && item.text.contains(it.name) && Regex("更在行|找${it.name}|问问${it.name}|交给${it.name}|归${it.name}|${it.name}(来|会|那里|那边)").containsMatchIn(item.text) } ?: return
        _state.update { s -> s.copy(items = s.items.map { if (it.key == key) it.copy(forward = target.id) else it }) }
    }

    override fun onCleared() {
        val cid = _state.value.conversationId
        if (cid != null && teamHub.openConversation == cid) teamHub.openConversation = null
        if (cid != null && _state.value.localOnly) kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { runCatching { localChats.markRead(cid) } }
        super.onCleared()
    }

    fun onInput(value: String) = _state.update { it.copy(input = value, voiceMode = if (value.isNotEmpty()) false else it.voiceMode) }

    /** 发送输入框中的内容。 */
    fun send() = send(_state.value.input, fromInput = true)

    /** 发送指定内容（建议问题、重试），不清空输入框。 */
    fun send(text: String) = send(text, fromInput = false)

    /** 语音输入的结果：直接发送，进入语音对话模式（回复会朗读）。会话还没建好时先存着，建好后再发。 */
    fun sendVoice(text: String) {
        _state.update { it.copy(voiceMode = true) }
        if (_state.value.conversationId == null) {
            queuedVoice = text
            return
        }
        send(text, fromInput = false)
    }

    private var queuedVoice: String? = null

    /** 请求朗读某条回复（消息下方的“朗读”按钮）。 */
    fun speak(key: String) = _state.update { it.copy(speakKey = key) }

    fun onSpoken() = _state.update { it.copy(speakKey = null) }

    /** 附一张图（相册或拍照）：压缩到长边 1600、JPEG 80。 */
    fun attach(bitmap: android.graphics.Bitmap) {
        if (!_state.value.canAttach) return
        viewModelScope.launch {
            val a = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val scale = 1600f / maxOf(bitmap.width, bitmap.height)
                val scaled = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true) else bitmap
                val out = java.io.ByteArrayOutputStream()
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                val thumbScale = 240f / maxOf(scaled.width, scaled.height)
                val thumb = android.graphics.Bitmap.createScaledBitmap(scaled, (scaled.width * thumbScale).toInt().coerceAtLeast(1), (scaled.height * thumbScale).toInt().coerceAtLeast(1), true)
                Attachment(UUID.randomUUID().toString(), android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP), thumb)
            }
            _state.update { it.copy(attachments = (it.attachments + a).take(3)) }
        }
    }

    fun removeAttachment(id: String) = _state.update { s -> s.copy(attachments = s.attachments.filterNot { it.id == id }) }

    private fun send(text: String, fromInput: Boolean) {
        val images = if (fromInput) _state.value.attachments else emptyList()
        // 只有图片没有文字时，默认问“这是什么、要我做什么”
        val content = text.trim().ifEmpty { if (images.isNotEmpty()) "帮我看看这张图，需要我做什么吗？" else "" }
        val conversationId = _state.value.conversationId ?: return
        if (content.isEmpty() || _state.value.sending || _state.value.readOnly) return
        if (_state.value.isGroup) {
            sendGroup(content, fromInput)
            return
        }
        if (images.isNotEmpty()) _state.update { it.copy(attachments = emptyList()) }

        val assistantKey = UUID.randomUUID().toString()
        _state.update { s ->
            s.copy(
                input = if (fromInput) "" else s.input,
                sending = true,
                // 智能体的会话标题就是它的名字，不跟着第一句话变
                title = if (s.items.isEmpty() && s.agent == null) content.take(40) else s.title,
                // 发出新消息后，旧的“接着问”建议收起
                items = s.items.map { if (it.suggestions.isEmpty()) it else it.copy(suggestions = emptyList()) } +
                    ChatItem(
                        key = UUID.randomUUID().toString(),
                        role = MessageRole.User,
                        text = if (images.isEmpty()) content else "$content\n（附图 ${images.size} 张）",
                    ) +
                    ChatItem(key = assistantKey, role = MessageRole.Assistant, text = "", streaming = true),
            )
        }

        sendJob = viewModelScope.launch {
            try {
                // 按轮决定去哪个端点（docs/R05_PLAN.md W11.1，需求 17.3）：
                // 被挡住就把这个问题留在本机，原因原样给主人看，绝不换个端点重试。
                // 每一轮都当作要用家里数据（客户端猜不准这句话涉不涉及家庭数据，宁可保守）。
                // 手机直连那一路不经过家里的端点，它有自己的授权页（设置→手机直连云端）。
                if (!_state.value.onDevice) {
                    val blocked = endpoints.applyForTurn(needsHouseholdData = true)
                        .let { (it as? com.hearth.core.data.endpoint.RouteResult.Blocked)?.reason }
                    if (blocked != null) {
                        finish(assistantKey, error = blocked, retryInput = content, retryable = true)
                        refreshPending()
                        return@launch
                    }
                }
                val history = _state.value.items
                    .filter { it.key != assistantKey && it.error == null && it.text.isNotBlank() }
                    .dropLast(1) // 去掉刚加入的本轮用户消息
                    .map { DeviceAgent.Turn(if (it.role == MessageRole.User) "user" else "assistant", it.text) }
                val events = if (_state.value.onDevice) {
                    // 手机直连云端：本机跑智能体循环，工具与情境来自家里的 Hearth
                    if (_state.value.harness) phoneHarness.send(conversationId, history, content)
                    else deviceAgent.send(conversationId, history, content, images.map { it.base64 })
                } else {
                    // 家里的管家。家里连不上时按 C-2 自动降级：直连云端 → 端侧模型，本轮不丢
                    homeWithFallback(conversationId, content, images, history)
                }
                events.collect { event -> apply(assistantKey, content, event) }
                finish(assistantKey, error = null)
                markForward(assistantKey)
                val done = _state.value.items.firstOrNull { it.key == assistantKey }
                if (_state.value.voiceMode && done != null && done.error == null && done.text.isNotBlank()) {
                    _state.update { it.copy(speakKey = assistantKey) }
                }
            } catch (e: HearthException) {
                // 最后一道闸（docs/R05_PLAN.md W11.3，任务 21.3）：家里、直连、端侧模型全不通时，
                // 这句话里能认出来的提醒（「明早 8 点提醒我…」）先在手机上落进离线队列，
                // 联网后由 BackgroundWork 补交给家里。认不出时间的句子不硬凑，照常报错给主人。
                if (e.isNetwork && !_state.value.onDevice && tryOfflineCapture(content, assistantKey)) {
                    refreshPending()
                    return@launch
                }
                finish(assistantKey, error = e.message, retryInput = content, retryable = true)
            } catch (e: CancellationException) {
                finish(assistantKey, error = "已停止")
                throw e
            } catch (e: Exception) {
                finish(assistantKey, error = e.message ?: "连接中断", retryInput = content, retryable = true)
            }
            refreshPending()
        }
    }

    fun stop() {
        sendJob?.cancel()
    }

    /**
     * 离线兑现一句交代（docs/R05_PLAN.md W11.3）：只有真的落进队列才算成功。
     * 认不出时间（NotACommand）或参数不合规（Refused）都返回 false，由调用方把原本的错话给主人看，
     * 绝不拿一句「已记下」骗过一条其实没存住的话。
     */
    private suspend fun tryOfflineCapture(content: String, key: String): Boolean {
        val outcome = offline.capture(content)
        if (outcome !is com.hearth.core.data.offline.OfflineCapture.Queued) return false
        apply(
            key,
            content,
            EngineEvent.Text(
                "家里暂时连不上。先在手机上替你记下：「${outcome.title}」${outcome.dueLocal}，" +
                    "联网后自动交给家里创建（本机已排 ${outcome.queueSize} 条）。",
            ),
        )
        finish(key, error = null)
        return true
    }

    /**
     * 家里的对话 + 兜底自动切换（docs/shengji/UPGRADE_REQUIREMENTS.md C-2）：
     * 家里连不上（网络类失败）且直连已配置时，同一轮自动改走云端直连；直连也不可用时试端侧模型；
     * 都不行才把错误交给用户。只在「还没有输出任何字」时降级，避免重复回答。
     */
    private fun homeWithFallback(
        conversationId: String,
        content: String,
        images: List<Attachment>,
        history: List<DeviceAgent.Turn>,
    ): Flow<EngineEvent> {
        val home = chat.send(conversationId, content, images.map { it.base64 to "image/jpeg" })
        var emitted = false
        return home
            .onEach { emitted = true }
            .catch { e ->
                val direct = cloudModels.current()
                val fallback = e is HearthException &&
                    e.isNetwork &&
                    !emitted &&
                    router.shouldFallbackToDirect(
                        homeError = true,
                        directUsable = direct.usable,
                        directBudgetExceeded = usageReporter.exceeded(),
                    )
                if (!fallback) throw e
                if (direct.usable) {
                    emit(EngineEvent.Text("(家里暂时连不上，改用手机直连的云端模型回答)\n"))
                    emitAll(deviceAgent.send(conversationId, history, content))
                } else {
                    val llm = onDeviceLlm.current()
                    if (llm == null) throw e
                    emit(EngineEvent.Text("(家里暂时连不上，用手机上的离线模型回答；家里的数据看不到)\n"))
                    emitAll(
                        llm.generate(
                            "你是家里的管家，但暂时离线。基于你知道的情况简要回答；涉及家里数据的问题如实说明看不到。用户说：$content",
                            512,
                        ).map { EngineEvent.Text(it) },
                    )
                }
            }
    }

    fun retry(item: ChatItem) {
        val input = item.retryInput ?: return
        // 移除失败的那一轮（用户消息 + 失败回复），重新发送
        _state.update { s ->
            val index = s.items.indexOfFirst { it.key == item.key }
            s.copy(items = if (index > 0) s.items.subList(0, index - 1) else s.items)
        }
        send(input, fromInput = false)
    }

    fun dismissPendingHint() = _state.update { it.copy(pendingConfirmations = 0) }

    /** 卡片上的“撤销”。 */
    fun undoCard(itemKey: String, index: Int) {
        val card = cardAt(itemKey, index) ?: return
        val journalId = card.card.undo ?: return
        updateCard(itemKey, index) { it.copy(busy = true) }
        viewModelScope.launch {
            butler.undo(journalId)
                .onSuccess { updateCard(itemKey, index) { it.copy(busy = false, resolved = "已撤销") } }
                .onFailure { e -> updateCard(itemKey, index) { it.copy(busy = false, resolved = e.message ?: "撤销失败") } }
        }
    }

    /** 对话里直接确认 / 拒绝一项待确认操作。 */
    fun decideCard(itemKey: String, index: Int, approve: Boolean) {
        val card = cardAt(itemKey, index) ?: return
        val pendingId = card.card.pendingId ?: return
        updateCard(itemKey, index) { it.copy(busy = true) }
        viewModelScope.launch {
            inbox.decide(pendingId, approve)
                .onSuccess {
                    knownPending = knownPending - pendingId
                    updateCard(itemKey, index) { it.copy(busy = false, resolved = if (approve) "已确认，办好了" else "已拒绝") }
                    _state.update { s -> s.copy(pendingConfirmations = (s.pendingConfirmations - 1).coerceAtLeast(0)) }
                }
                .onFailure { e -> updateCard(itemKey, index) { it.copy(busy = false, resolved = e.message ?: "操作失败") } }
        }
    }

    /** 结果卡上的「撤销」（需求 11.3）：按管家日志 ID 走同一个撤销接口。 */
    fun undoResult(itemKey: String, journalId: String) = runResultCard(itemKey, "u:$journalId") {
        butler.undo(journalId).map { it }
    }

    /** 结果卡上的「确认 / 不用」：与动作卡走同一个待确认接口。 */
    fun confirmResult(itemKey: String, pendingId: String, approve: Boolean) = runResultCard(itemKey, "p:$pendingId") {
        // 端侧管家的待确认在手机上（健康档案、群聊提议）：直接在本机办，不走家里的接口
        if (_state.value.localOnly) {
            runCatching { registry.resolvePending(pendingId, approve) }.map { (st, text) ->
                when (st) {
                    "approved" -> if (text.isNotBlank()) text.lineSequence().first().take(60) else "已确认，办好了"
                    "rejected" -> "不用了"
                    else -> "没办成：" + text.take(60)
                }
            }
        } else inbox.decide(pendingId, approve).onSuccess { knownPending = knownPending - pendingId }.map { if (approve) "已确认，办好了" else "已拒绝" }
    }

    /** 结果卡上的决定题：选一个选项交给管家继续办。 */
    fun chooseResult(itemKey: String, matterId: String, option: String) = runResultCard(itemKey, "m:$matterId") {
        butler.decideMatter(matterId, option).map { "已选「$option」" }
    }

    /**
     * 结果卡上的一行共用的执行包装：先转圈防重复点，完了把结果文案留在卡里。
     * 失败也写结果（如实说明），不让主人以为点动了。
     */
    private fun runResultCard(itemKey: String, key: String, block: suspend () -> Result<String>) {
        _state.update { s -> s.copy(items = s.items.map { if (it.key == itemKey) it.copy(cardBusy = key) else it }) }
        viewModelScope.launch {
            val text = runCatching { block() }.getOrNull()?.fold({ it }, { e -> e.message ?: "没办成" }) ?: "没办成，请重试"
            _state.update { s ->
                s.copy(
                    items = s.items.map { item ->
                        if (item.key != itemKey) item
                        else item.copy(cardBusy = null, cardStates = item.cardStates + (key to text))
                    },
                )
            }
        }
    }

    private fun cardAt(itemKey: String, index: Int): CardState? =
        _state.value.items.firstOrNull { it.key == itemKey }?.cards?.getOrNull(index)?.takeIf { it.resolved == null && !it.busy }

    private fun updateCard(itemKey: String, index: Int, f: (CardState) -> CardState) = _state.update { s ->
        s.copy(
            items = s.items.map { item ->
                if (item.key != itemKey) item
                else item.copy(cards = item.cards.mapIndexed { i, c -> if (i == index) f(c) else c })
            },
        )
    }

    /**
     * 呈现卡的按钮（R06 B-10）：先转圈防重复点，3 秒内回写结果。
     * ask 把这句话预填到输入框（已在聊天页，即预填）；open 交界面导航；其余按结果归约。
     */
    fun cardAction(itemKey: String, cardIndex: Int, actionIndex: Int) {
        val pc = _state.value.items.firstOrNull { it.key == itemKey }?.presentedCards?.getOrNull(cardIndex) ?: return
        val action = pc.card.actions.getOrNull(actionIndex) ?: return
        if (pc.busy || pc.dismissed) return
        val kind = action.doIt.kindName()
        updatePresented(itemKey, cardIndex) { it.onStart() }
        viewModelScope.launch {
            butler.cardAction(pc.card.id, actionIndex).fold(
                onSuccess = { res ->
                    val prompt = res.prompt
                    if (kind == "ask" && !prompt.isNullOrBlank()) onInput(prompt)
                    updatePresented(itemKey, cardIndex) { it.afterAction(res.ok, res.result, res.undo.firstOrNull(), kind) }
                },
                onFailure = { e -> updatePresented(itemKey, cardIndex) { it.copy(busy = false, result = e.message ?: "没办成，请重试") } },
            )
        }
    }

    /** 收起一张呈现卡（走 dismiss 接口，不静默）。 */
    fun cardDismiss(itemKey: String, cardIndex: Int) {
        val pc = _state.value.items.firstOrNull { it.key == itemKey }?.presentedCards?.getOrNull(cardIndex) ?: return
        if (pc.dismissed) return
        updatePresented(itemKey, cardIndex) { it.copy(busy = true) }
        viewModelScope.launch {
            butler.cardDismiss(pc.card.id)
            updatePresented(itemKey, cardIndex) { it.copy(busy = false, dismissed = true) }
        }
    }

    /** 撤销一张呈现卡刚做成的事（有 undo 项时）。 */
    fun cardUndo(itemKey: String, cardIndex: Int) {
        val pc = _state.value.items.firstOrNull { it.key == itemKey }?.presentedCards?.getOrNull(cardIndex) ?: return
        val journalId = pc.undoJournalId ?: return
        updatePresented(itemKey, cardIndex) { it.copy(busy = true) }
        viewModelScope.launch {
            butler.undo(journalId)
                .onSuccess { text -> updatePresented(itemKey, cardIndex) { it.afterUndo(text) } }
                .onFailure { e -> updatePresented(itemKey, cardIndex) { it.copy(busy = false, result = e.message ?: "撤销失败") } }
        }
    }

    private fun updatePresented(itemKey: String, index: Int, f: (PresentedCard) -> PresentedCard) = _state.update { s ->
        s.copy(
            items = s.items.map { item ->
                if (item.key != itemKey) item
                else item.copy(presentedCards = item.presentedCards.mapIndexed { i, c -> if (i == index) f(c) else c })
            },
        )
    }

    private fun apply(key: String, input: String, event: EngineEvent) {
        // R06 M7 B-13：本轮引擎调过 advice_publish → 讨论页顶部提示「建议已更新 · 查看」
        val advicePublished = event is EngineEvent.ToolCall && event.name == "advice_publish"
        _state.update { s ->
            s.copy(
                adviceUpdated = advicePublished || s.adviceUpdated,
                items = s.items.map { item ->
                    if (item.key != key) return@map item
                    when (event) {
                        is EngineEvent.Text -> item.copy(text = item.text + event.delta)
                        EngineEvent.TextReset -> item.copy(text = "")
                        is EngineEvent.ToolCall ->
                            if (item.tools.any { it.id == event.id }) item
                            else item.copy(tools = item.tools + ToolStep(event.id, event.name, done = false))
                        is EngineEvent.ToolResult -> item.copy(
                            tools = item.tools.map { if (it.id == event.id) it.copy(done = true) else it },
                            cards = event.card?.let { item.cards + CardState(it) } ?: item.cards,
                        )
                        is EngineEvent.Suggestions -> item.copy(suggestions = event.items)
                        is EngineEvent.ResultCard -> item.copy(resultCard = event.card)
                        is EngineEvent.Card -> item.copy(presentedCards = item.presentedCards + PresentedCard(event.card))
                        is EngineEvent.Done -> item.copy(streaming = false, tools = item.tools.map { it.copy(done = true) })
                        is EngineEvent.Error -> item.copy(
                            streaming = false,
                            error = event.message,
                            retryable = event.retryable,
                            retryInput = if (event.retryable) input else null,
                        )
                    }
                },
            )
        }
    }

    private fun finish(key: String, error: String?, retryInput: String? = null, retryable: Boolean = false) {
        _state.update { s ->
            s.copy(
                sending = false,
                items = s.items.map { item ->
                    if (item.key != key) item
                    else item.copy(
                        streaming = false,
                        tools = item.tools.map { it.copy(done = true) },
                        error = item.error ?: error?.takeIf { item.text.isEmpty() || it == "已停止" },
                        retryable = item.retryable || retryable,
                        retryInput = item.retryInput ?: retryInput,
                    )
                },
            )
        }
    }

    private suspend fun refreshPending() {
        val current = inbox.pending().getOrNull()?.map { it.id }?.toSet() ?: return
        val fresh = current - knownPending
        knownPending = current
        if (fresh.isNotEmpty()) _state.update { it.copy(pendingConfirmations = fresh.size) }
    }
}
