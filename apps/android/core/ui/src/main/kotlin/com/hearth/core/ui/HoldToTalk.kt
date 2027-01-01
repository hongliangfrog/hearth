package com.hearth.core.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hearth.core.designsystem.theme.HearthTheme
import kotlinx.coroutines.withTimeoutOrNull

/*
 * 「按住说话」（需求 11.5、W7.3）：长按直接在端上起识别，松开发送，上滑取消。
 * 与 VoiceInputButton（系统全屏识别页）并存：这里用 SpeechRecognizer，需要麦克风权限；
 * 没权限、没有识别服务、识别失败都会给一句人话说明，绝不静默吞掉。
 */

/** 没事件时的等待上限：只为推进「按住计时」，不代表取消。 */
private const val IDLE_WAIT_MS = 40L

/** 端上语音识别控制器；状态用 Compose State 暴露，界面据此变色、变文案。 */
@Stable
class SpeechController(private val context: Context) {

    /** 这台手机有没有可用的语音识别服务 */
    val available: Boolean = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

    var listening by mutableStateOf(false)
        private set

    /** 手指已越过上滑取消线（界面变红，提示「松开取消」） */
    var cancelArmed by mutableStateOf(false)
        private set

    /** 最近一次给主人看的一句说明（识别失败、没权限）；null 表示没有 */
    var hint by mutableStateOf<String?>(null)
        private set

    /** 识别出的文字交给调用方发送（每次组合刷新，避免记住旧 lambda） */
    var onResult: ((String) -> Unit)? = null
    /** 没麦克风权限时去系统弹窗要（由 [rememberSpeechController] 接上）；没接上就只给一句说明 */
    var requestPermission: (() -> Unit)? = null

    /** 系统权限弹窗的结果：给了就提醒再点一下；没给就说怎么开（以前点麦克风只写「要先允许」，没有任何入口） */
    fun onPermissionResult(granted: Boolean) {
        hint = if (granted) "已允许麦克风，再点一下就能说话" else "没有麦克风权限，到系统设置里打开后才能说话"
    }

    private var recognizer: SpeechRecognizer? = null

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            hint = null
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            listening = false
            cancelArmed = false
            hint = speechErrorText(error)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            cancelArmed = false
            val text = results?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                hint = null
                onResult?.invoke(text)
            } else {
                hint = speechErrorText(SPEECH_ERROR_NO_MATCH)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun hasPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 起识别。没服务、没权限时只给一句说明，不抛异常。 */
    fun start() {
        if (listening || !available) return
        if (!hasPermission()) {
            val ask = requestPermission
            if (ask != null) { hint = null; ask() } else hint = "要先允许使用麦克风"
            return
        }
        hint = null
        cancelArmed = false
        listening = true
        val r = recognizer ?: runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (r == null) {
            listening = false
            hint = "这台手机用不了按住说话，点一下麦克风也能说"
            return
        }
        recognizer = r
        runCatching {
            r.setRecognitionListener(listener)
            r.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1),
            )
        }.onFailure {
            listening = false
            hint = "识别没起来，先打字说吧"
        }
    }

    /** 松手发送：停止采集，等结果回调（`SpeechRecognizer` 只有 `stopListening()`，没有 `stopRecognizing()`）。*/
    fun finish() {
        if (!listening) return
        listening = false
        cancelArmed = false
        runCatching { recognizer?.stopListening() }
    }

    /** 上滑取消：这次的语音丢掉。*/
    fun cancel() {
        if (!listening) return
        listening = false
        cancelArmed = false
        runCatching { recognizer?.cancel() }
    }

    /** 无障碍后备：点一下开始，再点一下发送。 */
    fun toggle() {
        if (listening) finish() else start()
    }

    /** 手势的上滑距离（像素）：界面据此决定要不要变红。 */
    fun trackDrag(dragUpPx: Float) {
        cancelArmed = isCancelArmed(dragUpPx)
    }

    fun release() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        listening = false
        cancelArmed = false
    }
}

/** 记住一个识别控制器；离开组合时释放。 */
@Composable
fun rememberSpeechController(onResult: (String) -> Unit): SpeechController {
    val context = LocalContext.current
    val controller = remember(context) { SpeechController(context) }
    val permission = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        controller.onPermissionResult(granted)
    }
    controller.requestPermission = { permission.launch(Manifest.permission.RECORD_AUDIO) }
    controller.onResult = onResult
    DisposableEffect(controller) { onDispose { controller.release() } }
    return controller
}

/**
 * 按住说话按钮。
 * - 按住超过 [HOLD_MIN_MS] 毫秒起识别，松开发送
 * - 上滑超过 [CANCEL_DRAG_DP] 取消
 * - 轻点走 [SpeechController.toggle]（无障碍后备，也让不习惯长按的人能用）
 */
@Composable
fun HoldToTalkButton(
    onResult: (String) -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 52.dp,
    enabled: Boolean = true,
    /** 识别失败 / 缺权限时的一句说明（null 表示没有），由调用方显示在输入条附近 */
    onHint: (String?) -> Unit = {},
    controller: SpeechController = rememberSpeechController(onResult),
) {
    LaunchedEffect(controller.hint) { onHint(controller.hint) }
    val g = HearthTheme.glass
    val error = MaterialTheme.colorScheme.error
    val cancelPx = with(LocalDensity.current) { CANCEL_DRAG_DP.dp.toPx() }
    val listening = controller.listening
    val armed = controller.cancelArmed

    val bg = when {
        armed -> error.copy(alpha = 0.24f)
        listening -> g.accent.copy(alpha = 0.28f)
        else -> g.cardStrong
    }
    val tint = when {
        armed -> error
        listening -> g.accent
        else -> g.ink
    }
    val desc = when {
        !controller.available -> "语音输入"
        armed -> "松开手指，取消这次说话"
        listening -> "正在听，松开发送，上滑取消"
        else -> "按住说话，或点一下切换语音输入"
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .semantics { contentDescription = desc }
            .then(
                if (!enabled) Modifier
                else Modifier
                    .clickable(enabled = true, onClickLabel = desc) { controller.toggle() }
                    .pointerInput(cancelPx) { holdToTalk(controller, cancelPx) }
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (armed) Icons.Rounded.Close else Icons.Rounded.Mic,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size * 0.46f),
        )
    }
}

/** 手势主体：按住到点才起识别，松手按 [classifyHold] 的结论发送或取消。 */
private suspend fun PointerInputScope.holdToTalk(controller: SpeechController, cancelPx: Float) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var started = false
        while (true) {
            val waited = SystemClock.uptimeMillis() - down.uptimeMillis
            val budget = if (started) IDLE_WAIT_MS else (HOLD_MIN_MS - waited).coerceAtLeast(16L)
            val event = withTimeoutOrNull(budget) { awaitPointerEvent(PointerEventPass.Main) }
            if (event == null) {
                // 一直按着没移动：到点起识别
                if (!started && waited >= HOLD_MIN_MS) {
                    started = true
                    controller.start()
                }
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            // 先记下“是否被别人抢走”，因为下面我们自己也会 consume
            val stolen = change.isConsumed
            val dragUp = (down.position.y - change.position.y).coerceAtLeast(0f)
            if (started) controller.trackDrag(dragUp)
            val outcome = classifyHold(
                pressedMs = change.uptimeMillis - down.uptimeMillis,
                dragUpPx = dragUp,
                stolen = stolen,
                started = started,
                cancelPx = cancelPx,
            )
            // 真的开始识别了就把住手势，别被列表滚动或点击抢走
            if (started) change.consume()
            if (change.changedToUpIgnoreConsumed()) {
                when (outcome) {
                    HoldOutcome.Send -> controller.finish()
                    HoldOutcome.Cancel -> if (started) controller.cancel()
                    HoldOutcome.Tap -> Unit // 轻点交给 clickable
                }
                break
            }
            if (stolen) {
                if (started) controller.cancel()
                break
            }
        }
        controller.trackDrag(0f)
    }
}
