package com.hearth.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.highlightedCodeBlock
import com.mikepenz.markdown.compose.elements.highlightedCodeFence
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor

/*
 * 助手气泡富文本：mikepenz/multiplatform-markdown-renderer 打底（GFM 全家桶 + 代码语法高亮，
 * 全离线、可选中、跟得上流式），公式（$$…$$）与 mermaid 图分块交给 WebView（KaTeX/mermaid）出顶级画质。
 * 内联 $…$ / \(…\) 走 LaTeX→Unicode 可读化，离线也看得懂。
 * 保留旧签名 MarkdownText(text, modifier, color)，调用点（气泡、全屏阅读页、复盘页）无需改动。
 */

@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurface) {
    val dark = isSystemInDarkTheme()
    val segments = remember(text) { segmentRich(text) }
    // 单段纯 Markdown 时不套额外列间距，观感与直接渲染一致
    val highlightComponents = remember {
        markdownComponents(codeBlock = highlightedCodeBlock, codeFence = highlightedCodeFence)
    }
    // 注意：不要在外层套 SelectionContainer —— mikepenz 的围栏代码块内部用 horizontalScroll，
    // 而 SelectionContainer 会以「无限宽」约束测量子节点，二者叠加会抛
    // IllegalStateException(Horizontally scrollable component ... infinity maximum width)，打开含代码块的会话即崩。
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (seg in segments) {
            when (seg) {
                is RichSeg.Markdown -> Markdown(
                    content = seg.text,
                    colors = markdownColor(text = color),
                    components = highlightComponents,
                )
                is RichSeg.Math -> KatexBlock(latex = seg.latex, dark = dark)
                is RichSeg.Mermaid -> MermaidBlock(code = seg.code, dark = dark)
            }
        }
    }
}
