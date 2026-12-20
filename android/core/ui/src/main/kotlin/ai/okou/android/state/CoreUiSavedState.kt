package ai.okou.android.state

import ai.okou.android.DirectoryReturnFocus
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager

// Keep absent metadata out of the Activity Bundle, especially in nested return histories.
fun savedRecord(vararg fields: Pair<String, Any?>): HashMap<String, Any> =
    HashMap<String, Any>().apply {
        for ((key, value) in fields) {
            if (value != null) put(key, value)
        }
    }

const val MAX_SAVED_SEARCH_QUERY_CHARS = 256

@Composable
fun rememberSettingsFlag(): MutableState<Boolean> = rememberSaveable { mutableStateOf(false) }

@Composable
fun rememberSettingsChoiceFocus(): MutableState<String?> = rememberSaveable { mutableStateOf(null) }

@Composable
fun rememberMermaidSourceExpansion(): MutableState<Boolean?> = rememberSaveable {
    mutableStateOf(null)
}

data class DirectoryOpeningRow(val index: Int, val offset: Int?)

@Composable
fun rememberDirectoryOpeningRow(vararg inputs: Any?): MutableState<DirectoryOpeningRow?> =
    rememberSaveable(
        *inputs,
        stateSaver =
            listSaver<DirectoryOpeningRow?, Any?>(
                save = { row ->
                    if (row == null) emptyList() else listOf(row.index, row.offset)
                },
                restore = { values ->
                    (values.getOrNull(0) as? Int)?.let { index ->
                        DirectoryOpeningRow(index, values.getOrNull(1) as? Int)
                    }
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
fun rememberDirectoryReturnFocus(vararg inputs: Any?): DirectoryReturnFocus {
    val inputMode = LocalInputModeManager.current
    return rememberSaveable(
        *inputs,
        saver =
            listSaver<DirectoryReturnFocus, Any?>(
                save = { focus ->
                    val request = focus.pending
                    if (request == null || request.rowKey.length > MAX_SAVED_SEARCH_QUERY_CHARS)
                        emptyList()
                    else
                        listOf(
                            request.rowKey,
                            request.inputMode == InputMode.Keyboard,
                            request.previousIndex,
                            request.rowOffset,
                        )
                },
                restore = { fields ->
                    DirectoryReturnFocus().also { focus ->
                        val rowKey = (fields.getOrNull(0) as? String)?.ifEmpty { null }
                        if (rowKey != null) {
                            val mode =
                                when (fields.getOrNull(1) as? Boolean) {
                                    true -> InputMode.Keyboard
                                    false -> InputMode.Touch
                                    null -> inputMode.inputMode
                                }
                            focus.returningFrom(
                                rowKey,
                                mode,
                                keyboardOnly = false,
                                previousIndex = fields.getOrNull(2) as? Int,
                                rowOffset = fields.getOrNull(3) as? Int,
                            )
                        }
                    }
                },
            ),
    ) {
        DirectoryReturnFocus()
    }
}
