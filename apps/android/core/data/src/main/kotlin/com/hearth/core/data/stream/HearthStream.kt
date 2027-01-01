package com.hearth.core.data.stream

import com.hearth.core.data.session.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.random.Random

/** 服务端实时通道发来的“有新东西”信号（docs/LEAP.md L3.1）。事件不带内容，收到后按原接口拉取。 */
/** Reminders：提醒有变化，立刻同步并重设本机闹钟（docs/TAKEOVER.md 1.0 收敛：提醒必达） */
enum class StreamEvent { Outbox, Pending, Command, Reminders }

enum class StreamState { Off, Connecting, Live, Backoff }

/**
 * 实时通道客户端（docs/LEAP.md L3.2）：
 * - 连接 GET /api/v1/stream（SSE），读超时 2 分钟（服务端 45 秒一次心跳）；
 * - 断线后指数退避重连：1s → 2s → 4s … 最长 5 分钟，带 ±20% 抖动，避免全家手机同时重连；
 * - 401 表示令牌失效：停止重连，等重新配对；
 * - [start] / [stop] 由前台服务或 App 前台状态控制，本类不自己常驻。
 */
@Singleton
class HearthStream @Inject constructor(
    baseClient: OkHttpClient,
    private val session: SessionStore,
) {
    private val client = baseClient.newBuilder()
        .readTimeout(2, TimeUnit.MINUTES)
        .retryOnConnectionFailure(true)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _events = MutableSharedFlow<StreamEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<StreamEvent> = _events.asSharedFlow()

    private val _state = MutableStateFlow(StreamState.Off)
    val state: StateFlow<StreamState> = _state.asStateFlow()

    /** 重连成功时发一次：期间可能漏了事件，调用方应全量拉取一次。 */
    private val _reconnected = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val reconnected: SharedFlow<Unit> = _reconnected.asSharedFlow()

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { loop() }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        _state.value = StreamState.Off
    }

    private suspend fun loop() {
        var attempt = 0
        while (scope.isActive) {
            if (session.current() == null) {
                _state.value = StreamState.Off
                return
            }
            _state.value = StreamState.Connecting
            val outcome = runCatching { connectOnce { if (attempt > 0) _reconnected.tryEmit(Unit); attempt = 0 } }
                .getOrElse { Outcome.Failed }
            if (outcome == Outcome.Unauthorized) {
                _state.value = StreamState.Off
                return
            }
            attempt++
            _state.value = StreamState.Backoff
            delay(backoffMs(attempt))
        }
    }

    private enum class Outcome { Closed, Failed, Unauthorized }

    /** 建立一次连接，直到断开。onOpen 在连上时调用。 */
    private suspend fun connectOnce(onOpen: () -> Unit): Outcome {
        var outcome = Outcome.Closed
        // 相对路径由 ConnectionInterceptor 改写为当前家庭地址并附上令牌
        val request = Request.Builder()
            .url("http://hearth.invalid/api/v1/stream")
            .header("Accept", "text/event-stream")
            .build()
        callbackFlow {
            val source = EventSources.createFactory(client).newEventSource(
                request,
                object : EventSourceListener() {
                    override fun onOpen(eventSource: EventSource, response: Response) {
                        _state.value = StreamState.Live
                        onOpen()
                    }

                    override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                        when (type) {
                            "outbox" -> StreamEvent.Outbox
                            "pending" -> StreamEvent.Pending
                            "command" -> StreamEvent.Command
                            "reminders" -> StreamEvent.Reminders
                            else -> null
                        }?.let { trySend(it) }
                    }

                    override fun onClosed(eventSource: EventSource) {
                        channel.close()
                    }

                    override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                        outcome = if (response?.code == 401) Outcome.Unauthorized else Outcome.Failed
                        channel.close()
                    }
                },
            )
            awaitClose { source.cancel() }
        }.collect { _events.emit(it) }
        return outcome
    }

    companion object {
        private const val MAX_BACKOFF_MS = 5 * 60_000L

        /** 指数退避 + ±20% 抖动。导出便于测试。 */
        fun backoffMs(attempt: Int, random: Random = Random.Default): Long {
            val base = min(MAX_BACKOFF_MS, 1000L shl min(attempt - 1, 20).coerceAtLeast(0))
            val jitter = (base * 0.2 * (random.nextDouble() * 2 - 1)).toLong()
            return (base + jitter).coerceIn(500L, MAX_BACKOFF_MS)
        }
    }
}
