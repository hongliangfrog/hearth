package com.hearth.core.ui

/*
 * 「按住说话」的判定逻辑（需求 11.5、W7.3）。
 * 手势本身要 Compose 环境才能跑，但「这次按住算说话、算点击、还是算取消」
 * 是纯计算，抽出来便于 JUnit 覆盖，也保证界面和文案用的是同一套阈值。
 */

/** 按下多久才算“想说话”（比系统的轻触判定长一点，避免误触）。 */
const val HOLD_MIN_MS = 260L

/** 上滑多少像素算取消。 */
const val CANCEL_DRAG_DP = 80f

/** 一次按住的结果。 */
enum class HoldOutcome {
    /** 松手太快：当普通点击处理（切换语音输入），不启动识别 */
    Tap,

    /** 正常说完：把识别结果交出去 */
    Send,

    /** 上滑取消 / 手势被父级抢走 / 权限没给 */
    Cancel,
}

/** 上滑是否已经越过取消线（界面据此变红、提示「松开取消」）。 */
fun isCancelArmed(dragUpPx: Float, cancelPx: Float = CANCEL_DRAG_DP): Boolean = dragUpPx > cancelPx

/**
 * 一次按压结束时判定结果。
 * @param pressedMs 按下到松手的毫秒数
 * @param dragUpPx 向上滑动的距离（像素，向下为负）
 * @param stolen 手势是否被父容器抢走（列表滚动、系统弹窗）
 * @param started 是否真的启动过识别
 */
fun classifyHold(
    pressedMs: Long,
    dragUpPx: Float,
    stolen: Boolean,
    started: Boolean,
    holdMinMs: Long = HOLD_MIN_MS,
    cancelPx: Float = CANCEL_DRAG_DP,
): HoldOutcome = when {
    stolen -> if (started) HoldOutcome.Cancel else HoldOutcome.Tap
    isCancelArmed(dragUpPx, cancelPx) -> HoldOutcome.Cancel
    pressedMs < holdMinMs -> HoldOutcome.Tap
    started -> HoldOutcome.Send
    else -> HoldOutcome.Tap
}

/**
 * 系统语音识别的错误码 → 给主人看的一句话。
 * 数值与 android.speech.SpeechRecognizer 的 ERROR_* 常量一致（这里不引 Android 类，
 * 好让纯函数能在普通 JVM 测试里跑；调用方传进来的就是平台那几个常量）。
 */
const val SPEECH_ERROR_NETWORK = 2
const val SPEECH_ERROR_SERVER = 3
const val SPEECH_ERROR_AUDIO = 4
const val SPEECH_ERROR_CLIENT = 5
const val SPEECH_ERROR_SPEECH_TIMEOUT = 6
const val SPEECH_ERROR_NO_MATCH = 7
const val SPEECH_ERROR_BUSY = 8
const val SPEECH_ERROR_NO_PERMISSION = 9

fun speechErrorText(code: Int): String = when (code) {
    SPEECH_ERROR_NETWORK, SPEECH_ERROR_SERVER -> "语音识别要用网络，先检查一下连接"
    SPEECH_ERROR_AUDIO -> "麦克风好像没收到声音"
    SPEECH_ERROR_NO_PERMISSION -> "要先允许使用麦克风"
    SPEECH_ERROR_SPEECH_TIMEOUT, SPEECH_ERROR_NO_MATCH -> "没听清，再说一遍？"
    SPEECH_ERROR_BUSY, SPEECH_ERROR_CLIENT -> "上一次识别还没结束，稍等一下"
    else -> "这次没识别出来"
}
