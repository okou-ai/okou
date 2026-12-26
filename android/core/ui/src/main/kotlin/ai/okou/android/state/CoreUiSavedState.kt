package ai.okou.android.state

import ai.okou.android.DirectoryReturnFocus
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import kotlin.enums.EnumEntries
import kotlin.enums.enumEntries

// Keep absent metadata out of the Activity Bundle, especially in nested return histories.
fun savedRecord(vararg fields: Pair<String, Any?>): HashMap<String, Any> =
    HashMap<String, Any>().apply {
        for ((key, value) in fields) {
            if (value != null) put(key, value)
        }
    }

const val MAX_SAVED_SEARCH_QUERY_CHARS = 256

private val DefaultSavedKeySaver =
    savedKeySaver(hasInitial = false, maxChars = MAX_SAVED_SEARCH_QUERY_CHARS)

private fun savedKeySaver(hasInitial: Boolean, maxChars: Int): Saver<MutableState<String?>, Any> =
    Saver(
        save = { state ->
            state.value?.takeIf { it.length <= maxChars } ?: if (hasInitial) false else null
        },
        restore = { saved -> mutableStateOf((saved as? String)?.takeIf { it.length <= maxChars }) },
    )

@Composable
fun rememberSavedBoolean(initial: Boolean = false): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(initial)
}

@Composable
fun rememberSavedNullableBoolean(initial: Boolean? = null): MutableState<Boolean?> =
    rememberSaveable {
        mutableStateOf(initial)
    }

@Composable
fun rememberSavedInt(initial: Int = 0): MutableIntState = rememberSaveable {
    mutableIntStateOf(initial)
}

@Composable
fun rememberSavedInt(init: () -> Int): MutableIntState = rememberSaveable {
    mutableIntStateOf(init())
}

@Composable
fun rememberSavedLong(initial: Long = 0L): MutableLongState = rememberSaveable {
    mutableLongStateOf(initial)
}

@Composable
fun rememberSavedFloat(initial: Float = 0f): MutableFloatState = rememberSaveable {
    mutableFloatStateOf(initial)
}

@Composable
inline fun <reified T : Enum<T>> rememberSavedEnum(initial: T): MutableState<T> =
    rememberSavedEnum(initial, enumEntries<T>())

@PublishedApi
@Composable
internal fun <T : Enum<T>> rememberSavedEnum(
    initial: T,
    entries: EnumEntries<T>,
): MutableState<T> =
    rememberSaveable(
        saver =
            remember(entries, initial) {
                Saver<MutableState<T>, String>(
                    save = { it.value.name },
                    restore = { name ->
                        mutableStateOf(entries.firstOrNull { it.name == name } ?: initial)
                    },
                )
            },
    ) {
        mutableStateOf(initial)
    }

@Composable
inline fun <reified T : Enum<T>> rememberSavedNullableEnum(initial: T? = null): MutableState<T?> =
    rememberSavedNullableEnum(initial, enumEntries<T>())

@PublishedApi
@Composable
internal fun <T : Enum<T>> rememberSavedNullableEnum(
    initial: T?,
    entries: EnumEntries<T>,
): MutableState<T?> {
    val hasInitial = initial != null
    return rememberSaveable(
        saver =
            remember(entries, hasInitial) {
                Saver<MutableState<T?>, Any>(
                    save = { state -> state.value?.name ?: if (hasInitial) false else null },
                    restore = { saved ->
                        mutableStateOf(
                            (saved as? String)?.let { name ->
                                entries.firstOrNull { it.name == name }
                            },
                        )
                    },
                )
            },
    ) {
        mutableStateOf(initial)
    }
}

@Composable
fun rememberSavedKey(
    initial: String? = null,
    maxChars: Int = MAX_SAVED_SEARCH_QUERY_CHARS,
): MutableState<String?> {
    require(maxChars >= 0) { "maxChars must be non-negative: $maxChars" }
    val effectiveInitial = initial?.takeIf { it.length <= maxChars }
    val hasInitial = effectiveInitial != null
    val saver =
        if (!hasInitial && maxChars == MAX_SAVED_SEARCH_QUERY_CHARS) DefaultSavedKeySaver
        else remember(hasInitial, maxChars) { savedKeySaver(hasInitial, maxChars) }
    return rememberSaveable(saver = saver) { mutableStateOf(effectiveInitial) }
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

/**
 * Keys each page's state by its content key's class and text: a `SaveableStateHolder` takes only
 * keys a Bundle can hold, and most routes are plain classes.
 */
private class PageStateHolder(private val holder: SaveableStateHolder) : SaveableStateHolder {
    @Composable
    override fun SaveableStateProvider(key: Any, content: @Composable () -> Unit) =
        holder.SaveableStateProvider(text(key), content)

    override fun removeState(key: Any) = holder.removeState(text(key))

    private fun text(key: Any) = "${key.javaClass.name}:$key"
}

/** The saved state of the pages in a stack, one entry per page. */
@Composable
fun rememberPageStateHolder(): SaveableStateHolder {
    val holder = rememberSaveableStateHolder()
    return remember(holder) { PageStateHolder(holder) }
}

/**
 * Retains saved state for up to [limit] recently opened string-keyed pages, evicting older entries
 * as newer ones open. When [saveOnlyOpened] is true, pages composed before [open] omit their saved
 * providers so precomposed content cannot fill the Bundle or displace opened pages.
 */
@Stable
class RecentPageState
internal constructor(
    private val holder: SaveableStateHolder,
    private val recentIds: MutableState<List<String>>,
    private val limit: Int,
    private val saveOnlyOpened: Boolean,
) {
    init {
        require(limit > 0) { "limit must be positive: $limit" }
    }

    val lastId: String?
        get() = recentIds.value.lastOrNull()

    fun open(id: String): List<String> {
        val next = (recentIds.value - id) + id
        val evicted = next.dropLast(limit)
        recentIds.value = next.takeLast(limit)
        evicted.forEach(::remove)
        return evicted
    }

    fun remove(id: String) {
        holder.removeState(id)
    }

    @Composable
    fun Content(id: String, content: @Composable () -> Unit) {
        // Key by id so switching pages in place replaces the group rather than reusing
        // SaveableStateProvider's ReusableContent group, whose deferred aux update in Compose's
        // GapComposer otherwise leaks a stale compositeKeyHashCode into following siblings.
        key(id) {
            if (saveOnlyOpened) {
                holder.SaveableStateProvider(id) {
                    val registry = checkNotNull(LocalSaveableStateRegistry.current)
                    val openedRegistry =
                        remember(registry, recentIds, id) {
                            object : SaveableStateRegistry by registry {
                                // A page can be composed before the user selects it.
                                override fun registerProvider(
                                    key: String,
                                    valueProvider: () -> Any?,
                                ) =
                                    registry.registerProvider(key) {
                                        if (id in recentIds.value) valueProvider() else null
                                    }
                            }
                        }
                    CompositionLocalProvider(
                        LocalSaveableStateRegistry provides openedRegistry,
                        content = content,
                    )
                }
            } else holder.SaveableStateProvider(id, content)
        }
    }
}

@Composable
fun rememberRecentPageState(limit: Int, saveOnlyOpened: Boolean = false): RecentPageState {
    require(limit > 0) { "limit must be positive: $limit" }
    val holder = rememberSaveableStateHolder()
    val recentIds = rememberSaveable { mutableStateOf(emptyList<String>()) }
    return remember(holder, recentIds, limit, saveOnlyOpened) {
        RecentPageState(holder, recentIds, limit, saveOnlyOpened)
    }
}
