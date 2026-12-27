package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.SettingsSheet
import ai.okou.android.chat.CodeIconButton
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.updateFocusOutline
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

internal class StructureState(val document: DocumentStructure) {
    var showing by mutableStateOf(false)
    var sourceTarget by mutableStateOf<Int?>(null)
    val branches = document.nodes.filter { it.isBranch }.toSet()
    var expanded by mutableStateOf(branches.filter { it.parent == null }.toSet())
    var page by mutableIntStateOf(0)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StructureTabs(state: StructureState, interactive: Boolean) {
    val colors = MaterialTheme.colorScheme
    val selected = if (state.showing) 1 else 0
    PrimaryTabRow(
        selectedTabIndex = selected,
        containerColor = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        indicator = {
            TabRowDefaults.PrimaryIndicator(
                Modifier.tabIndicatorOffset(selected, matchContentSize = true),
                width = Dp.Unspecified,
                color = colors.onSurface,
            )
        },
        modifier = if (interactive) Modifier else Modifier.clearAndSetSemantics {},
    ) {
        for (tree in listOf(false, true)) {
            Tab(
                selected = state.showing == tree,
                enabled = interactive,
                onClick = {
                    state.sourceTarget = null
                    state.showing = tree
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text =
                        stringResource(
                            if (tree) R.string.artifact_structure
                            else R.string.artifact_structure_source,
                        ),
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
internal fun StructureActions(state: StructureState) {
    if (state.branches.isEmpty()) return
    CodeIconButton(
        R.drawable.okou_ic_unfold_more,
        R.string.artifact_structure_expand_all,
        {
            state.expanded = state.branches
            state.page = 0
        },
        enabled = state.expanded.size < state.branches.size,
    )
    CodeIconButton(
        R.drawable.okou_ic_unfold_less,
        R.string.artifact_structure_collapse_all,
        {
            state.expanded = emptySet()
            state.page = 0
        },
        enabled = state.expanded.isNotEmpty(),
    )
}

@Composable
internal fun StructureRows(
    state: StructureState,
    text: AnnotatedString,
    match: IntRange?,
    navigationKey: Any,
    interactive: Boolean,
    feedback: ((CopyFeedbackNotice) -> Unit)?,
    onSource: (DocumentNode) -> Unit,
) {
    val document = state.document
    val target = match?.let { document.at(it.first) }
    val expanded =
        remember(state.expanded, target) {
            state.expanded + generateSequence(target?.parent) { it.parent }
        }
    val rows = remember(document, expanded) { document.visible(expanded) }
    val pages = (rows.size + StructurePageSize - 1) / StructurePageSize
    // Find has its own cursor. Neither opening a hidden result nor paging through it changes
    // the user's position when Find closes.
    var searchPage by
        remember(target, navigationKey, rows) {
            mutableIntStateOf(if (target != null) rows.indexOf(target) / StructurePageSize else 0)
        }
    val page = (if (target == null) state.page else searchPage).coerceAtMost(pages - 1)
    var revealTop by remember { mutableStateOf(false) }
    val changePage: (Int) -> Unit = {
        if (target == null) state.page = it else searchPage = it
        revealTop = true
    }
    val first = page * StructurePageSize
    val copy =
        rememberStructuredPayloadCopy(
            R.string.artifact_content_copied,
            R.string.artifact_content_copy_failed,
            feedback,
        )
    val inputMode = LocalInputModeManager.current
    var inspection by
        remember(interactive) { mutableStateOf<Pair<DocumentNode, FocusRequester>?>(null) }
    if (pages > 1) PageNavigation(page, pages, changePage)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        for (index in first until minOf(first + StructurePageSize, rows.size)) {
            val node = rows[index]
            key(node) {
                val focus = remember { FocusRequester() }
                val bring = remember { BringIntoViewRequester() }
                if (interactive && index == first && revealTop) {
                    LaunchedEffect(page) {
                        bring.bringIntoView()
                        revealTop = false
                    }
                }
                val open = node in expanded
                StructureRow(
                    node,
                    open,
                    interactive,
                    text.subSequence(node.searchStart, node.searchEnd),
                    if (node === target && interactive) match.first - node.searchStart else null,
                    navigationKey,
                    Modifier.bringIntoViewRequester(bring).focusRequester(focus),
                    inspect = { inspection = node to focus },
                    toggle = {
                        state.expanded = if (open) state.expanded - node else state.expanded + node
                    },
                )
            }
        }
    }
    if (pages > 1) PageNavigation(page, pages, changePage)
    inspection?.let { (node, focus) ->
        val dismiss: () -> Unit = {
            inspection = null
            focus.restoreFocusIfKeyboard(inputMode)
        }
        SettingsSheet(
            title = stringResource(R.string.artifact_structure_details),
            onDismiss = dismiss,
            keyboardReadingBody = true,
        ) {
            val codeStyle =
                MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = OkouMonoFontFamily,
                    textDirection = TextDirection.Ltr,
                )
            Text(node.path, style = codeStyle)
            OkouActionButton(
                label = stringResource(R.string.artifact_structure_copy_path),
                onClick = {
                    copy { node.path }
                    dismiss()
                },
                treatment = OkouActionTreatment.Text,
            )
            node.value?.let { Text(it, style = codeStyle) }
            OkouActionButton(
                label = stringResource(R.string.artifact_structure_copy_node),
                onClick = {
                    copy(node.copy)
                    dismiss()
                },
                treatment = OkouActionTreatment.Text,
            )
            OkouActionButton(
                label = stringResource(R.string.artifact_structure_locate),
                onClick = {
                    inspection = null
                    onSource(node)
                },
                treatment = OkouActionTreatment.Text,
            )
        }
    }
}

@Composable
private fun StructureRow(
    node: DocumentNode,
    expanded: Boolean,
    interactive: Boolean,
    text: AnnotatedString,
    matchOffset: Int?,
    navigationKey: Any,
    modifier: Modifier,
    inspect: () -> Unit,
    toggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val description =
        stringResource(
            if (expanded) UiR.string.okou_expanded else UiR.string.okou_collapsed,
        )
    val action =
        if (interactive) {
            Modifier.updateFocusOutline(RectangleShape, colors.onSurface)
                .combinedClickable(
                    onClick = if (node.isBranch) toggle else inspect,
                    onLongClick = if (node.isBranch) inspect else null,
                    onLongClickLabel = stringResource(R.string.artifact_structure_details),
                )
                .semantics(mergeDescendants = true) {
                    if (node.isBranch) stateDescription = description
                }
        } else Modifier
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(action)
            .padding(start = (8 + 10 * node.depth.coerceAtMost(5)).dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (node.isBranch) {
            Icon(
                painterResource(
                    if (expanded) UiR.drawable.okou_ic_expand_more
                    else UiR.drawable.okou_ic_chevron_right,
                ),
                null,
                Modifier.size(24.dp),
            )
        } else Spacer(Modifier.size(24.dp))
        val range = structurePreviewRange(text, matchOffset)
        val preview =
            if (range == text.indices) text
            else
                buildAnnotatedString {
                    if (range.first > 0) append('…')
                    append(text.subSequence(range.first, range.last + 1))
                    if (range.last < text.lastIndex) append('…')
                }
        val layout = remember(preview) { mutableStateOf<TextLayoutResult?>(null) }
        val target =
            if (matchOffset != null) {
                val bring = remember { BringIntoViewRequester() }
                val offset = matchOffset - range.first + (if (range.first > 0) 1 else 0)
                BringTextRangeIntoView(bring, layout.value, offset..offset, navigationKey)
                Modifier.bringIntoViewRequester(bring)
            } else Modifier
        Text(
            text = preview,
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp, vertical = 8.dp).then(target),
            onTextLayout = { if (matchOffset != null) layout.value = it },
            style =
                MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = OkouMonoFontFamily,
                    textDirection = TextDirection.Ltr,
                ),
            maxLines = if (matchOffset != null) Int.MAX_VALUE else 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (node.isBranch) {
            Text(
                node.childCount.toString(),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
            CodeIconButton(
                UiR.drawable.okou_ic_more_horiz,
                R.string.artifact_structure_details,
                inspect,
            )
        }
    }
}

@Composable
private fun PageNavigation(page: Int, count: Int, select: (Int) -> Unit) {
    val locale = LocalLocale.current.platformLocale
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(
                R.string.artifact_find_count,
                numbers.format(page + 1),
                numbers.format(count),
            ),
            Modifier.weight(1f).padding(start = 8.dp),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
        )
        CodeIconButton(
            R.drawable.okou_ic_keyboard_arrow_up,
            R.string.artifact_structure_previous,
            { select(page - 1) },
            enabled = page > 0,
        )
        CodeIconButton(
            R.drawable.okou_ic_keyboard_arrow_down,
            R.string.artifact_structure_next,
            { select(page + 1) },
            enabled = page + 1 < count,
        )
    }
}
