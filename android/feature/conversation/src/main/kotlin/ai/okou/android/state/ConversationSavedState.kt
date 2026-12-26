package ai.okou.android.state

import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.TextRange

private const val MAX_SAVED_CONVERSATION_EVENT_ID_CHARS = 36

internal data class ConversationSharePosition(
    val key: String?,
    val index: Int,
    val offset: Int,
    val selectionPresented: Boolean = false,
)

@Composable
internal fun rememberConversationSharePosition(): MutableState<ConversationSharePosition?> =
    rememberSaveable(
        stateSaver =
            listSaver<ConversationSharePosition?, Any>(
                save = { position ->
                    position
                        ?.let {
                            listOf(it.key.orEmpty(), it.index, it.offset, it.selectionPresented)
                        }
                        .orEmpty()
                },
                restore = { saved ->
                    saved
                        .takeIf { it.isNotEmpty() }
                        ?.let {
                            ConversationSharePosition(
                                (it[0] as String).ifEmpty { null },
                                it[1] as Int,
                                it[2] as Int,
                                it[3] as Boolean,
                            )
                        }
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
fun rememberConversationCodeVisit(): MutableState<ConversationCodeVisit?> =
    rememberSaveable(
        stateSaver =
            Saver<ConversationCodeVisit?, Map<*, *>>(
                save = { visit ->
                    val target = visit?.target
                    if (
                        visit == null ||
                            target == null ||
                            target.messageId.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS ||
                            target.path.length > 512
                    ) {
                        null
                    } else
                        savedRecord(
                            "threadId" to visit.threadId,
                            "messageId" to target.messageId,
                            "bodyIndex" to target.bodyIndex,
                            "path" to target.path,
                            "anchorId" to visit.anchor?.eventId,
                            "anchorOffset" to visit.anchor?.offsetDp,
                            "previewOffset" to visit.previewOffsetPx,
                            "expanded" to visit.expanded,
                        )
                },
                restore = { fields ->
                    ConversationCodeVisit(
                        fields["threadId"] as String,
                        ConversationCodeTarget(
                            fields["messageId"] as String,
                            fields["bodyIndex"] as Int,
                            fields["path"] as String,
                        ),
                        (fields["anchorId"] as? String)?.takeIf(String::isNotEmpty)?.let {
                            ConversationAnchor(it, fields["anchorOffset"] as Float)
                        },
                        fields["previewOffset"] as Int,
                        fields["expanded"] as Boolean,
                    )
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
fun rememberConversationLinkPosition(): MutableState<ConversationLinkPosition?> =
    rememberSaveable(
        stateSaver =
            listSaver<ConversationLinkPosition?, Any>(
                save = { position ->
                    val target = position?.destination
                    // Chat event and run IDs are UUIDs. Link fragments arrive as text.
                    if (
                        target == null ||
                            target.positioned ||
                            target.id.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS
                    ) {
                        emptyList()
                    } else listOf(target.id, target.isRun)
                },
                restore = { (eventId, isRun) ->
                    ConversationLinkPosition(
                        destination =
                            ConversationFindTarget(eventId as String, null, isRun as Boolean),
                    )
                },
            ),
    ) {
        mutableStateOf(null)
    }

class ConversationFindHost(savedVisit: ConversationFindVisit? = null) {
    var visit by mutableStateOf(savedVisit)
}

@Composable
fun rememberConversationFindHost(): ConversationFindHost {
    val inputMode = LocalInputModeManager.current
    return rememberSaveable(
        saver =
            Saver<ConversationFindHost, Map<*, *>>(
                save = { host ->
                    val visit = host.visit ?: return@Saver null
                    val query = visit.savedQuery()
                    val target = visit.target
                    if (
                        visit.threadId.isEmpty() ||
                            visit.threadId.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS ||
                            query.text.length > MAX_SAVED_SEARCH_QUERY_CHARS ||
                            (target != null &&
                                target.id.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS)
                    ) {
                        return@Saver null
                    }
                    val focusedResult =
                        visit.focusedResult?.takeIf {
                            it.isNotEmpty() && it.length <= MAX_SAVED_CONVERSATION_EVENT_ID_CHARS
                        }
                    val pendingReturn =
                        visit.returnFocus.pending?.takeIf {
                            it.rowKey.isNotEmpty() &&
                                it.rowKey.length <= MAX_SAVED_CONVERSATION_EVENT_ID_CHARS
                        }
                    savedRecord(
                        "threadId" to visit.threadId,
                        "query" to query.text,
                        "selectionStart" to query.selection.start,
                        "selectionEnd" to query.selection.end,
                        "firstIndex" to visit.position.firstVisibleItemIndex,
                        "firstOffset" to visit.position.firstVisibleItemScrollOffset,
                        "focusedResult" to focusedResult,
                        "openingIndex" to visit.openingRow?.index,
                        "openingOffset" to visit.openingRow?.offset,
                        "returnKey" to pendingReturn?.rowKey,
                        "returnByKeyboard" to
                            pendingReturn?.let { it.inputMode == InputMode.Keyboard },
                        "returnPreviousIndex" to pendingReturn?.previousIndex,
                        "returnRowOffset" to pendingReturn?.rowOffset,
                        "restoreActionsFocus" to visit.restoreActionsFocus.takeIf { it },
                        "focusOnEntry" to visit.focusOnEntry.takeIf { it },
                        "hasTarget" to true.takeIf { target != null },
                        "targetId" to target?.id?.takeIf { it.isNotEmpty() },
                        "markdownBlockPath" to
                            target?.markdownBlockPath?.takeIf {
                                it.isNotEmpty() && it.length <= 128
                            },
                        "isRun" to true.takeIf { target?.isRun == true },
                        "bodyIndex" to target?.bodyIndex,
                        "markdownImage" to
                            target?.markdownImage?.takeIf { it.isNotEmpty() && it.length <= 512 },
                        "positioned" to true.takeIf { target?.positioned == true },
                    )
                },
                restore = { fields ->
                    val threadId = (fields["threadId"] as? String)?.ifEmpty { null }
                    if (threadId == null) ConversationFindHost()
                    else {
                        val text = fields["query"] as? String ?: ""
                        val start =
                            (fields["selectionStart"] as? Int ?: text.length).coerceIn(
                                0,
                                text.length,
                            )
                        val end =
                            (fields["selectionEnd"] as? Int ?: text.length).coerceIn(0, text.length)
                        val firstIndex = (fields["firstIndex"] as? Int ?: 0).coerceAtLeast(0)
                        val firstOffset = (fields["firstOffset"] as? Int ?: 0).coerceAtLeast(0)
                        val focusedResult = (fields["focusedResult"] as? String)?.ifEmpty { null }
                        val openingRow =
                            (fields["openingIndex"] as? Int)?.let { index ->
                                DirectoryOpeningRow(index, fields["openingOffset"] as? Int)
                            }
                        val returnKey = (fields["returnKey"] as? String)?.ifEmpty { null }
                        val returnMode =
                            when (fields["returnByKeyboard"] as? Boolean) {
                                true -> InputMode.Keyboard
                                false -> InputMode.Touch
                                null -> inputMode.inputMode
                            }
                        val returnPreviousIndex = fields["returnPreviousIndex"] as? Int
                        val returnRowOffset = fields["returnRowOffset"] as? Int
                        val restoreActionsFocus = fields["restoreActionsFocus"] as? Boolean ?: false
                        val focusOnEntry = fields["focusOnEntry"] as? Boolean ?: false
                        val hasTarget = fields["hasTarget"] as? Boolean ?: false
                        val targetId = (fields["targetId"] as? String)?.ifEmpty { null }
                        val target =
                            if (hasTarget && targetId != null) {
                                ConversationFindTarget(
                                    id = targetId,
                                    markdownBlockPath =
                                        (fields["markdownBlockPath"] as? String)?.ifEmpty { null },
                                    isRun = fields["isRun"] as? Boolean ?: false,
                                    bodyIndex = fields["bodyIndex"] as? Int,
                                    markdownImage =
                                        (fields["markdownImage"] as? String)?.ifEmpty { null },
                                    initiallyPositioned = fields["positioned"] as? Boolean ?: false,
                                )
                            } else null
                        ConversationFindHost(
                            ConversationFindVisit(
                                    transcript = null,
                                    rows = emptyList(),
                                    artifactCards = false,
                                    restoreActionsFocus = restoreActionsFocus,
                                    threadId = threadId,
                                    initialQuery = text,
                                    initialSelection = TextRange(start, end),
                                    initialFirstVisibleItemIndex = firstIndex,
                                    initialFirstVisibleItemScrollOffset = firstOffset,
                                    initialFocusedResult = focusedResult,
                                    initialOpeningRow = openingRow,
                                    initialTarget = target,
                                    initialFocusOnEntry = focusOnEntry,
                                    awaitingSnapshot = true,
                                )
                                .also { visit ->
                                    if (returnKey != null) {
                                        visit.returnFocus.returningFrom(
                                            returnKey,
                                            returnMode,
                                            keyboardOnly = false,
                                            previousIndex = returnPreviousIndex,
                                            rowOffset = returnRowOffset,
                                        )
                                    }
                                },
                        )
                    }
                },
            ),
    ) {
        ConversationFindHost()
    }
}
