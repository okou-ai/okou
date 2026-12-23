package ai.okou.android.artifacts

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.LocalPagerSettled
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsChoiceSheet
import ai.okou.android.chat.CodeIconButton
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.pageBottomInset
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

internal val LocalDiffNavigation = compositionLocalOf<DiffNavigation?> { null }

// Reselecting the same destination after scrolling is a new request.
internal class DiffJump(val offset: Int)

internal class DiffNavigation(val changes: List<DiffChange>, val scrollState: ScrollState) {
    var selected by mutableIntStateOf(0)
        private set

    var jump by mutableStateOf<DiffJump?>(null)
        private set

    fun select(index: Int, offset: Int = changes[index].offset) {
        selected = index
        jump = DiffJump(offset)
    }
}

@Composable
internal fun DiffReadingArea(
    diff: UnifiedDiff?,
    active: Boolean,
    scrollState: ScrollState,
    content: @Composable (Modifier) -> Unit,
) {
    if (diff == null) {
        content(Modifier)
        return
    }
    val navigation = remember(diff, scrollState) { DiffNavigation(diff.changes, scrollState) }
    Column(
        Modifier.fillMaxSize().pageBottomInset(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CompositionLocalProvider(LocalDiffNavigation provides navigation) {
            content(Modifier.weight(1f))
        }
        val interactive = active && LocalDestinationInteractive.current && LocalPagerSettled.current
        CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
            DiffNavigationBar(navigation, interactive)
        }
    }
}

@Composable
private fun DiffNavigationBar(navigation: DiffNavigation, interactive: Boolean) {
    val changes = navigation.changes
    val selected = navigation.selected
    val file = changes[selected].file
    val title = stringResource(R.string.artifact_diff_jump)
    val locale = LocalLocale.current.platformLocale
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val position =
        stringResource(
            R.string.artifact_find_count,
            numbers.format(selected + 1),
            numbers.format(changes.size),
        )
    val description = stringResource(UiR.string.artifact_metadata, file.path, position)
    val trigger = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    var open by remember(navigation, interactive) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    var height by remember { mutableIntStateOf(0) }
    if (interactive) ViewerBottomControls(with(LocalDensity.current) { height.toDp() })
    Column(
        Modifier.widthIn(max = 768.dp).fillMaxWidth().onSizeChanged { height = it.height },
    ) {
        HorizontalDivider(thickness = OkouSpace.hairline)
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 4.dp)
                .then(if (interactive) Modifier else Modifier.clearAndSetSemantics {}),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Text actions are ink, as on iOS; amber stays for a primary commit.
            TextButton(
                onClick = { open = true },
                enabled = interactive,
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
                modifier =
                    Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(trigger).semantics {
                        contentDescription = title
                        stateDescription = description
                        liveRegion = LiveRegionMode.Polite
                    },
            ) {
                Text(
                    file.path.substringAfterLast('/'),
                    Modifier.weight(1f).clearAndSetSemantics {},
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    position,
                    Modifier.padding(horizontal = 4.dp).clearAndSetSemantics {},
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                )
                Icon(
                    painterResource(UiR.drawable.okou_ic_expand_more),
                    null,
                    Modifier.size(ButtonDefaults.IconSize),
                )
            }
            CodeIconButton(
                R.drawable.ic_keyboard_arrow_up,
                R.string.artifact_diff_previous,
                { navigation.select(selected - 1) },
                enabled = selected > 0,
            )
            CodeIconButton(
                R.drawable.ic_keyboard_arrow_down,
                R.string.artifact_diff_next,
                { navigation.select(selected + 1) },
                enabled = selected < changes.lastIndex,
            )
        }
    }
    if (open) {
        val dismiss: () -> Unit = {
            open = false
            trigger.restoreFocusIfKeyboard(inputMode)
        }
        SettingsChoiceSheet(
            title = title,
            dismiss = dismiss,
            options = remember(changes) { changes.withIndex().toList() },
            selectedIndex = selected,
            optionKey = { it.value.offset.toString() },
        ) { (index, change), focus ->
            val group = change.file
            val fileLabel =
                stringResource(
                    UiR.string.artifact_metadata,
                    group.path,
                    stringResource(R.string.artifact_diff_lines, group.added, group.removed),
                )
            Column {
                if (change.heading != null && changes.getOrNull(index - 1)?.file !== group) {
                    TextButton(
                        onClick = {
                            dismiss()
                            navigation.select(index, group.start)
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
                        modifier =
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { heading() },
                    ) {
                        Text(
                            fileLabel,
                            Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                }
                SettingsChoiceRow(
                    label = change.heading ?: fileLabel,
                    selected = selected == index,
                    enabled = true,
                    onClick = {
                        dismiss()
                        navigation.select(index)
                    },
                    modifier = focus,
                )
            }
        }
    }
}

/** Decorate the single selectable Text, never the clipboard, Find or Quote strings. */
@Composable
internal fun Modifier.diffBackgrounds(
    diff: UnifiedDiff?,
    navigation: DiffNavigation?,
    textLayout: () -> TextLayoutResult?,
): Modifier {
    if (diff == null) return this
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
    val dark = LocalOkouDarkMode.current
    val added = if (dark) Color(0xFF173C2A) else Color(0xFFD9F1DF)
    val removed = if (dark) Color(0xFF512828) else Color(0xFFFBE0DE)
    return drawWithCache {
        val layout = textLayout()
        if (layout == null) return@drawWithCache onDrawBehind {}
        val bands =
            diff.bands.map { band ->
                val top = layout.getLineTop(layout.getLineForOffset(band.start))
                val bottom = layout.getLineBottom(layout.getLineForOffset(band.last))
                val color =
                    when (band.kind) {
                        DiffLine.Added -> added
                        DiffLine.Removed -> removed
                        // Headers step up the neutral layers over the code block's hover fill.
                        DiffLine.File -> okouColors.fillPressed
                        DiffLine.Hunk -> okouColors.fillSelected
                    }
                DiffBounds(band.start, top, bottom - top, color)
            }
        onDrawBehind {
            val current = navigation?.jump?.offset ?: diff.changes.first().offset
            for (band in bands) {
                val start = Offset(0f, band.top)
                val selected = band.offset == current
                // The selected change keeps its band and gains a muted start rule: selection is
                // neutral, never amber.
                drawRect(band.color, start, Size(size.width, band.height))
                if (selected) {
                    drawRect(colors.onSurfaceVariant, start, Size(3.dp.toPx(), band.height))
                }
            }
        }
    }
}

private class DiffBounds(val offset: Int, val top: Float, val height: Float, val color: Color)
