package com.hearth.core.ui

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import java.util.Locale
import java.util.UUID

/**
 * 语音播报（docs/PRODUCT_BACKLOG.md 3E.1）：使用系统 TTS 引擎，文字不出手机。
 * 引擎未就绪时先把要说的话存起来，就绪后再说；手机没有中文语音包时静默失败。
 */
class Speaker(context: Context) {
    private var ready = false
    private var queued: String? = null
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                tts.language = Locale.SIMPLIFIED_CHINESE
                queued?.let { speakNow(it) }
                queued = null
            }
        }
    }

    fun speak(text: String) {
        val plain = plainForSpeech(text)
        if (plain.isBlank()) return
        if (ready) speakNow(plain) else queued = plain
    }

    fun stop() {
        queued = null
        if (ready) tts.stop()
    }

    fun release() {
        tts.stop()
        tts.shutdown()
    }

    private fun speakNow(text: String) {
        // TTS 单次长度有限制，按句子切开排队播放
        val chunks = text.chunkedBySentence(TextToSpeech.getMaxSpeechInputLength() - 1)
        chunks.forEachIndexed { i, c ->
            tts.speak(c, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, UUID.randomUUID().toString())
        }
    }
}

@Composable
fun rememberSpeaker(): Speaker {
    val context = LocalContext.current
    val speaker = remember { Speaker(context) }
    DisposableEffect(speaker) { onDispose { speaker.release() } }
    return speaker
}

/** 去掉 Markdown 标记、链接地址和表情外的符号，只留能读出来的文字。 */
fun plainForSpeech(markdown: String): String = markdown
    .replace(Regex("```[\\s\\S]*?```"), "")
    .replace(Regex("`([^`]*)`"), "$1")
    .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
    .replace(Regex("(?m)^\\s{0,3}(#{1,6}|[-*+]|\\d+\\.|>)\\s+"), "")
    .replace(Regex("[*_~|]+"), "")
    .replace("¥", "人民币")
    .replace(Regex("[ \\t]+"), " ")
    .replace(Regex("\\n{2,}"), "\n")
    .trim()

internal fun String.chunkedBySentence(max: Int): List<String> {
    if (length <= max) return listOf(this)
    val out = mutableListOf<String>()
    val sb = StringBuilder()
    for (part in split(Regex("(?<=[。！？!?\\n])"))) {
        if (sb.length + part.length > max && sb.isNotEmpty()) {
            out += sb.toString()
            sb.clear()
        }
        if (part.length > max) part.chunked(max).forEach { out += it } else sb.append(part)
    }
    if (sb.isNotEmpty()) out += sb.toString()
    return out
}
