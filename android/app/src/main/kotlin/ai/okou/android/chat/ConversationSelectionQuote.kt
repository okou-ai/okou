package ai.okou.android.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.ProcessTextKey
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.text.AnnotatedString

internal object ConversationTextContextMenuKeys {
    data object Quote

    data object Fork

    data object SelectAll

    data class ProcessText(val id: Int)
}

internal fun HistoryMessage.canQuoteSelection(): Boolean =
    role == HistoryRole.Assistant &&
        isOutputReply() &&
        !streaming &&
        !queued &&
        !rejected &&
        blocks.none { it.kind == HistoryBlockKind.Error }

internal fun Modifier.conversationSelectionContextMenu(
    selectionState: SelectionState,
    context: Context,
    selectAllLabel: String,
    inputModeManager: InputModeManager,
    quoteLabel: String? = null,
    forkLabel: String? = null,
    eventId: String? = null,
    onQuote: ((ConversationSelectionQuote) -> Boolean)? = null,
    onFork: ((ConversationSelectionQuote) -> Boolean)? = null,
): Modifier {
    val hasQuote = quoteLabel != null && onQuote != null
    val hasFork = forkLabel != null && onFork != null
    if (!hasQuote && !hasFork) return this
    return filterTextContextMenuComponents { component ->
        if (component.key != TextContextMenuKeys.SelectAllKey && component.key !is ProcessTextKey) {
            true
        } else {
            conversationSelectionRawText(selectionState.selectedTexts).trimJsWhitespace().isEmpty()
        }
    }
        .appendTextContextMenuComponents {
            val selectedTexts = selectionState.selectedTexts
            val selectableTexts = selectionState.getSelectableTexts()
            val selection =
                normalizeConversationSelectionQuote(
                    selectedTexts = selectedTexts,
                    selectableTexts = selectableTexts,
                    eventId = eventId,
                ) ?: return@appendTextContextMenuComponents
            if (quoteLabel != null && onQuote != null) {
                item(key = ConversationTextContextMenuKeys.Quote, label = quoteLabel) {
                    if (onQuote(selection)) {
                        selectionState.clear()
                    }
                    close()
                }
            }
            if (forkLabel != null && onFork != null) {
                item(key = ConversationTextContextMenuKeys.Fork, label = forkLabel) {
                    if (onFork(selection)) {
                        selectionState.clear()
                    }
                    close()
                }
            }
            if (!isEntireSelection(selectedTexts, selectableTexts)) {
                item(key = ConversationTextContextMenuKeys.SelectAll, label = selectAllLabel) {
                    selectionState.selectAll()
                    if (inputModeManager.inputMode != InputMode.Touch) {
                        close()
                    }
                }
            }
            val processText = conversationSelectionRawText(selectedTexts)
            val processTextActivities = queryProcessTextActivities(context)
            if (processTextActivities.isNotEmpty()) {
                val packageManager = context.packageManager
                separator()
                processTextActivities.forEachIndexed { index, resolveInfo ->
                    item(
                        key = ConversationTextContextMenuKeys.ProcessText(index),
                        label = resolveInfo.loadLabel(packageManager).toString(),
                    ) {
                        launchProcessTextActivity(context, resolveInfo, processText)
                        close()
                    }
                }
            }
        }
}

private fun conversationSelectionRawText(texts: List<AnnotatedString>): String =
    texts.joinToString("\n") { it.text }.replace("\u2060", "")

internal fun normalizeConversationSelectionQuote(
    selectedTexts: List<AnnotatedString>,
    selectableTexts: List<AnnotatedString>,
    eventId: String? = null,
): ConversationSelectionQuote? {
    val quote = conversationSelectionRawText(selectedTexts).trimJsWhitespace()
    if (quote.isEmpty()) return null
    val normalizedEventId = eventId?.takeIf { it.isNotBlank() }
    val resolvedRange =
        if (normalizedEventId != null) {
            val visibleText = conversationSelectionRawText(selectableTexts)
            val first = visibleText.indexOf(quote)
            val last = if (first >= 0) visibleText.lastIndexOf(quote) else -1
            if (first >= 0 && first == last) {
                ConversationSelectionRange(first, first + quote.length)
            } else null
        } else null
    // Backend schema requires eventId and range to be paired; omit both when range is ambiguous.
    return ConversationSelectionQuote(
        quote = quote,
        eventId = normalizedEventId.takeIf { resolvedRange != null },
        range = resolvedRange,
    )
}

private fun isEntireSelection(
    selectedTexts: List<AnnotatedString>,
    selectableTexts: List<AnnotatedString>,
): Boolean {
    val nonEmptySelectable = selectableTexts.filter { it.isNotEmpty() }
    if (nonEmptySelectable.isEmpty()) return true
    val nonEmptySelected = selectedTexts.filter { it.isNotEmpty() }
    return nonEmptySelected.size == nonEmptySelectable.size &&
        nonEmptySelected.indices.all { index ->
            nonEmptySelected[index].length == nonEmptySelectable[index].length
        }
}

private fun createProcessTextIntent(): Intent =
    Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")

private fun queryProcessTextActivities(context: Context): List<ResolveInfo> {
    val packageManager = context.packageManager
    val intent = createProcessTextIntent()
    val resolved =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION") packageManager.queryIntentActivities(intent, 0)
        }
    return resolved.filter { info -> info.hasProcessTextPermission(context) }
}

private fun ResolveInfo.hasProcessTextPermission(context: Context): Boolean {
    val info = activityInfo ?: return false
    val packageName = info.packageName
    val className = info.name
    if (packageName.isNullOrEmpty() || className.isNullOrEmpty()) return false
    return context.packageName == packageName || info.hasProcessTextPermission(context)
}

private fun ActivityInfo.hasProcessTextPermission(context: Context): Boolean {
    val requiredPermission = permission
    return exported &&
        (requiredPermission == null ||
            context.checkSelfPermission(requiredPermission) == PackageManager.PERMISSION_GRANTED)
}

private fun launchProcessTextActivity(
    context: Context,
    resolveInfo: ResolveInfo,
    selectedText: String,
) {
    val activityInfo = resolveInfo.activityInfo ?: return
    val packageName = activityInfo.packageName
    val className = activityInfo.name
    if (packageName.isNullOrEmpty() || className.isNullOrEmpty()) return
    val intent =
        createProcessTextIntent()
            .putExtra(Intent.EXTRA_PROCESS_TEXT, selectedText)
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            .setClassName(packageName, className)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // External PROCESS_TEXT target can be uninstalled or disabled after the menu opened.
    }
}
