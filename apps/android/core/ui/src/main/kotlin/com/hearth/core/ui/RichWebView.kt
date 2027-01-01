package com.hearth.core.ui

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/*
 * 公式与图表的 WebView 渲染器：块级 $$…$$ 走 KaTeX，```mermaid 走 mermaid，都从 CDN 取库。
 * 关键取舍——离线/加载失败也不留白：HTML 里先放原始 LaTeX/代码，JS 只是"升级"排版；
 * 真取不到库时至少是可读的源码。高度由页面 JS 通过桥回传，Compose 侧撑开。
 */

private const val KATEX_CSS = "https://cdn.jsdelivr.net/npm/katex@0.16.11/dist/katex.min.css"
private const val KATEX_JS = "https://cdn.jsdelivr.net/npm/katex@0.16.11/dist/katex.min.js"
private const val MERMAID_JS = "https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.esm.min.mjs"

@Composable
fun KatexBlock(latex: String, dark: Boolean, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurface.toCss()
    val html = remember(latex, dark, ink) { katexHtml(latex, ink) }
    RichHtmlView(
        html = html,
        fallbackText = renderLatex(latex),
        modifier = modifier.fillMaxWidth(),
        maxHeightDp = 480,
    )
}

@Composable
fun MermaidBlock(code: String, dark: Boolean, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurface.toCss()
    val bg = MaterialTheme.colorScheme.surface.toCss()
    val html = remember(code, dark, ink) { mermaidHtml(code, ink, dark) }
    RichHtmlView(
        html = html,
        fallbackText = code,
        modifier = modifier.fillMaxWidth(),
        maxHeightDp = 640,
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun RichHtmlView(html: String, fallbackText: String, modifier: Modifier = Modifier, maxHeightDp: Int = 520) {
    val context = LocalContext.current
    val supported = remember { isWebViewAvailable() }
    if (!supported) {
        // 没有可用 WebView：退回可读源码（公式→Unicode，图→原始 mermaid）
        Box(
            modifier
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(12.dp),
        ) {
            Text(fallbackText, style = MaterialTheme.typography.bodyMedium, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
        }
        return
    }
    val density = context.resources.displayMetrics.density
    val height = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val handler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val bridge = remember { HeightBridge { px -> handler.post { if (px > 0) height.floatValue = px / density } } }
    val effH = height.floatValue.coerceIn(24f, maxHeightDp.toFloat()).dp
    AndroidView(
        modifier = modifier.height(effH).fillMaxWidth(),
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.loadsImagesAutomatically = true
                addJavascriptInterface(bridge, "Android")
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        // 布局稳定后兜底再测一次（ResizeObserver 未必每个内核都及时触发）
                        view.postDelayed({ view.evaluateJavascript("reportHeight()", null) }, 600)
                    }
                }
            }
        },
        update = { view ->
            if (view.tag != html) {
                view.tag = html
                height.floatValue = 0f
                view.loadDataWithBaseURL("https://cdn.jsdelivr.net/", html, "text/html", "utf-8", null)
            }
        },
    )
}

/** WebView 通过 JS 桥回写内容高度（在 IO 线程触发，回调里再 post 到主线程写 Compose 状态）。 */
private class HeightBridge(private val onHeight: (Int) -> Unit) {
    @JavascriptInterface
    fun h(px: Int) = onHeight(px)
}

/** 设备是否有可用的系统 WebView 内核（裁剪 ROM 可能没有；minSdk=26，getCurrentWebViewPackage 可直接调）。 */
private fun isWebViewAvailable(): Boolean =
    runCatching { WebView.getCurrentWebViewPackage() != null }.getOrDefault(false)

// —— HTML 模板 ——

private fun katexHtml(latex: String, ink: String): String = buildString {
    append("<!doctype html><html><head><meta charset='utf-8'>")
    append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
    append("<link rel='stylesheet' href='$KATEX_CSS'>")
    append("<script src='$KATEX_JS'></script>")
    append(baseStyle(ink))
    append("</head><body>")
    append("<div id='m'>")
    append(htmlEscape(renderLatex(latex))) // 预置可读兜底，JS 成功时被 KaTeX 覆盖
    append("</div>")
    append(reporter())
    append("<script>window.addEventListener('load',function(){try{katex.render(")
    append(jsString(latex))
    append(",document.getElementById('m'),{displayMode:true,throwOnError:false});}catch(e){}reportHeight();});</script>")
    append("</body></html>")
}

private fun mermaidHtml(code: String, ink: String, dark: Boolean): String = buildString {
    append("<!doctype html><html><head><meta charset='utf-8'>")
    append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
    append(baseStyle(ink))
    append("</head><body>")
    append("<pre class='mermaid'>")
    append(htmlEscape(code)) // 预置源码，mermaid 成功时被 SVG 替换
    append("</pre>")
    append(reporter())
    val theme = if (dark) "dark" else "default"
    append("<script type='module'>")
    append("import mermaid from '$MERMAID_JS';")
    append("mermaid.initialize({startOnLoad:false,theme:'$theme',securityLevel:'strict',flowchart:{useMaxWidth:true}});")
    append("try{await mermaid.run({querySelector:'.mermaid'});}catch(e){}")
    append("reportHeight();")
    append("</script>")
    append("</body></html>")
}

private fun baseStyle(ink: String): String =
    "<style>html,body{margin:0;padding:0;background:transparent;color:$ink;}" +
        "body{font:16px/1.5 -apple-system,'Roboto',sans-serif;}" +
        "#m,.katex{display:flex;justify-content:center;overflow-x:auto;padding:4px 2px;}" +
        ".katex{font-size:1.18em;}" +
        ".mermaid{display:flex;justify-content:center;margin:0;}" +
        "svg{max-width:100%;height:auto;}</style>"

private fun reporter(): String =
    "<script>function reportHeight(){try{Android.h(Math.ceil(document.body.getBoundingClientRect().height)||document.body.scrollHeight);}catch(e){}}" +
        "if('ResizeObserver'in window){new ResizeObserver(reportHeight).observe(document.body);}" +
        "window.addEventListener('load',reportHeight);reportHeight();</script>"

// —— 小工具 ——

private fun Color.toCss(): String {
    val c = this.toArgb()
    val a = (c ushr 24) and 0xFF
    val r = (c shr 16) and 0xFF
    val g = (c shr 8) and 0xFF
    val b = c and 0xFF
    return String.format("#%02X%02X%02X%02X", r, g, b, a)
}

private fun htmlEscape(s: String): String = s
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")

/** 转成 JS 双引号字符串字面量。 */
private fun jsString(s: String): String {
    val sb = StringBuilder("\"")
    for (ch in s) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> {}
            '\t' -> sb.append("\\t")
            '<' -> sb.append("\\u003C")
            '>' -> sb.append("\\u003E")
            else -> sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}
