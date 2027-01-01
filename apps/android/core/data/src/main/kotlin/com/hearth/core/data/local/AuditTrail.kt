package com.hearth.core.data.local

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 大模型调用摘要的待上传队列（拓扑 C：审计摘要回传家里汇总；连不上就攒着，最多 2000 条）。
 * 一行一条 X3Payloads.Audit 的 JSON——只有模型名、信任区、工具名、条数、字数、打码计数，**没有任何正文**。
 * 调试包另有完整请求留档 RequestTrace（只在本机，不上传）。
 */
@Singleton
class AuditTrail @Inject constructor(@ApplicationContext private val context: Context) {
    private val file: File get() = File(context.filesDir, "audit/pending.jsonl")

    @Synchronized
    fun append(a: X3Payloads.Audit) {
        runCatching {
            val f = file
            f.parentFile?.mkdirs()
            f.appendText(X3Payloads.auditToJson(a) + "\n")
            if (f.length() > 600_000) {
                val keep = f.readLines().takeLast(MAX)
                f.writeText(keep.joinToString("\n", postfix = "\n"))
            }
        }
    }

    /** 取出最多 n 条（不删）；上传成功后用 [drop] 删掉同样条数。 */
    @Synchronized
    fun peek(n: Int): List<String> = runCatching { file.takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }?.take(n) }.getOrNull().orEmpty()

    @Synchronized
    fun drop(n: Int) {
        runCatching {
            val f = file
            if (!f.exists()) return
            val rest = f.readLines().filter { it.isNotBlank() }.drop(n)
            if (rest.isEmpty()) f.delete() else f.writeText(rest.joinToString("\n", postfix = "\n"))
        }
    }

    private companion object { const val MAX = 2000 }
}
