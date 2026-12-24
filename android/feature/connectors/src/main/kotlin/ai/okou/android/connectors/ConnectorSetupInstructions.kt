package ai.okou.android.connectors

import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.okouFoldTurn
import ai.okou.android.designsystem.components.listsandrows.okouRowClickable
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.connectors.R
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import okhttp3.HttpUrl
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.HtmlInline
import org.commonmark.node.Link
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text as MarkdownText
import org.commonmark.parser.Parser

@Composable
internal fun ConnectorSetupInstructions(
    source: String,
    collapsible: Boolean,
    openGuide: (HttpUrl) -> Unit,
) {
    if (!collapsible) {
        GuideText(source, openGuide)
        return
    }
    var expanded by remember { mutableStateOf(false) }
    val state =
        stringResource(if (expanded) UiR.string.okou_expanded else UiR.string.okou_collapsed)
    SettingsGroup {
        OkouListItem(
            modifier =
                Modifier.semantics { stateDescription = state }
                    .okouRowClickable(enabled = true) { expanded = !expanded },
            trailingContent = { OkouRowChevron(Modifier.okouFoldTurn(expanded)) },
        ) {
            Text(stringResource(R.string.connector_setup_instructions))
        }
        if (expanded) {
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            GuideText(source, openGuide, Modifier.padding(vertical = OkouSpace.md))
        }
    }
}

@Composable
private fun GuideText(source: String, openGuide: (HttpUrl) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val launch by rememberUpdatedState(openGuide)
    val text =
        remember(source, colors.tertiary) {
            val links =
                TextLinkStyles(
                    style =
                        SpanStyle(
                            color = colors.tertiary,
                            textDecoration = TextDecoration.Underline,
                        ),
                )
            guideText(source, links) { launch(it) }
        }
    Text(
        text,
        modifier.padding(horizontal = OkouListDefaults.RowEdge),
        color = colors.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

// Keep catalog step numbers as written. Only parse inline formatting inside each paragraph.
private val guideParser = Parser.builder().enabledBlockTypes(emptySet()).build()

private fun guideText(source: String, links: TextLinkStyles, openGuide: (HttpUrl) -> Unit) =
    buildAnnotatedString {
        guideParser
            .parse(source)
            .accept(
                object : AbstractVisitor() {
                    override fun visit(node: Paragraph) {
                        if (node.previous != null) append("\n\n")
                        visitChildren(node)
                    }

                    override fun visit(node: MarkdownText) {
                        append(node.literal)
                    }

                    override fun visit(node: HtmlInline) {
                        append(node.literal)
                    }

                    override fun visit(node: HardLineBreak) {
                        append('\n')
                    }

                    override fun visit(node: SoftLineBreak) {
                        append('\n')
                    }

                    override fun visit(node: Code) {
                        withStyle(SpanStyle(fontFamily = OkouMonoFontFamily)) {
                            append(node.literal)
                        }
                    }

                    override fun visit(node: StrongEmphasis) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { visitChildren(node) }
                    }

                    override fun visit(node: Emphasis) {
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { visitChildren(node) }
                    }

                    override fun visit(node: Link) {
                        val url = TrustedPlatformUrls.parseHttpUrl(node.destination)?.url
                        if (url == null) visitChildren(node)
                        else
                            withLink(LinkAnnotation.Url(url.toString(), links) { openGuide(url) }) {
                                visitChildren(node)
                            }
                    }
                },
            )
    }
