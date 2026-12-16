package ai.okou.android.instructions

import ai.okou.android.chat.CachedCjkMarkdownParsers
import ai.okou.android.chat.conversationMarkdownStrikethroughExtension
import ai.okou.android.chat.conversationMarkdownTaskListExtension
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.StrongEmphasis
import org.commonmark.parser.IncludeSourceSpans

@Composable
fun rememberInstructionsMarkdown(source: String): OutputTransformation {
    val typography = MaterialTheme.typography
    val formatted =
        produceState<AnnotatedString?>(null, source, typography) {
            value =
                withContext(Dispatchers.Default) { styleInstructionsMarkdown(source, typography) }
        }
    // A new transformation identity restarts Compose's active platform input session.
    return remember(formatted) {
        OutputTransformation {
            val styled = formatted.value
            if (styled != null && styled.text.contentEquals(asCharSequence())) {
                styled.spanStyles.forEach { addStyle(it.item, it.start, it.end) }
            }
        }
    }
}

private val instructionsParsers =
    CachedCjkMarkdownParsers(
        listOf(conversationMarkdownStrikethroughExtension, conversationMarkdownTaskListExtension),
        IncludeSourceSpans.BLOCKS_AND_INLINES,
    )

private val linkWithStrikethroughDecoration =
    TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))

private val defaultInstructionsTypography = Typography()

fun styleInstructionsMarkdown(
    source: String,
    typography: Typography = defaultInstructionsTypography,
): AnnotatedString = buildAnnotatedString {
    append(source)
    val code = SpanStyle(fontFamily = FontFamily.Monospace)
    val emphasis = SpanStyle(fontStyle = FontStyle.Italic)
    val bold = SpanStyle(fontWeight = FontWeight.Bold)
    val strikethrough = SpanStyle(textDecoration = TextDecoration.LineThrough)
    val linkStyle = SpanStyle(textDecoration = TextDecoration.Underline)
    val struckLinkStyle = SpanStyle(textDecoration = linkWithStrikethroughDecoration)
    instructionsParsers
        .parse(source)
        .accept(
            object : AbstractVisitor() {
                private var strikethroughDepth = 0
                private var linkDepth = 0

                override fun visit(node: Heading) {
                    val headingStyle =
                        if (node.level == 1) typography.titleLarge else typography.titleMedium
                    style(
                        node,
                        bold.copy(
                            fontSize = headingStyle.fontSize,
                            letterSpacing = headingStyle.letterSpacing,
                        ),
                    )
                }

                override fun visit(node: StrongEmphasis) = style(node, bold)

                override fun visit(node: Emphasis) = style(node, emphasis)

                override fun visit(node: BlockQuote) = style(node, emphasis)

                override fun visit(node: Code) = style(node, code)

                override fun visit(node: FencedCodeBlock) = style(node, code)

                override fun visit(node: IndentedCodeBlock) = style(node, code)

                override fun visit(node: Link) {
                    linkDepth++
                    try {
                        style(node, if (strikethroughDepth > 0) struckLinkStyle else linkStyle)
                    } finally {
                        linkDepth--
                    }
                }

                override fun visit(node: CustomNode) {
                    when (node) {
                        is Strikethrough -> {
                            strikethroughDepth++
                            try {
                                style(node, if (linkDepth > 0) struckLinkStyle else strikethrough)
                            } finally {
                                strikethroughDepth--
                            }
                        }
                        is TaskListItemMarker -> style(node, code)
                        else -> visitChildren(node)
                    }
                }

                private fun style(node: Node, style: SpanStyle) {
                    node.sourceSpans.forEach { span ->
                        addStyle(style, span.inputIndex, span.inputIndex + span.length)
                    }
                    visitChildren(node)
                }
            },
        )
}
