package ai.okou.android

import android.content.res.Resources
import android.util.TypedValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSeparator
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.round
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred

/** Host the popup in the same window as the selection, including sheets and secure dialogs. */
@Composable
internal fun ProvideTextSelectionDropdown(content: @Composable () -> Unit) {
    val host = remember { TextDropdownHost() }
    CompositionLocalProvider(host.dropdown, content = content)
    host.session?.let { session -> key(session) { TextSelectionDropdown(session) } }
}

private class TextDropdownHost {
    var session by mutableStateOf<DropdownSession?>(null)
        private set

    // Foundation installs the native toolbar inside each field or selection container.
    // Resolve it at the secondary click, where that provider is in scope.
    val dropdown = LocalTextContextMenuDropdownProvider.providesComputed {
        val toolbar = LocalTextContextMenuToolbarProvider.currentValue
        val owner = LocalLifecycleOwner.currentValue
        object : TextContextMenuProvider {
            override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
                val next = DropdownSession(dataProvider, toolbar, owner)
                session?.close()
                session = next
                try {
                    next.closed.await()
                } finally {
                    if (session === next) session = null
                }
            }
        }
    }
}

private class DropdownSession(
    val provider: TextContextMenuDataProvider,
    val toolbar: TextContextMenuProvider?,
    val owner: LifecycleOwner,
) : TextContextMenuSession {
    val closed = CompletableDeferred<Unit>()
    val data by derivedStateOf(provider::data)

    override fun close() {
        closed.complete(Unit)
    }
}

@Composable
private fun TextSelectionDropdown(session: DropdownSession) {
    // A page can stay composed under the next page while the popup's window is still resumed.
    if (
        rememberEffectiveLifecycleState(session.owner) != Lifecycle.State.RESUMED ||
            session.data.components.isEmpty()
    ) {
        SideEffect { session.close() }
        return
    }

    val theme = LocalContext.current.theme
    val items = mutableListOf<WorkspaceMenuItem>()
    val separators = mutableSetOf<Int>()
    for (component in session.data.components) {
        when (component) {
            is TextContextMenuItem ->
                items +=
                    WorkspaceMenuItem(
                        label = component.label,
                        key = component.key,
                        icon = theme.actionIcon(component.leadingIcon),
                    ) {
                        component.onClick(session)
                    }
            TextContextMenuSeparator -> separators += items.size
            else -> {
                // Smart actions have no public click handler. Keep the entire menu together.
                LaunchedEffect(session) {
                    try {
                        checkNotNull(session.toolbar).showTextContextMenu(session.provider)
                    } finally {
                        // A touch request can cancel the same field's native toolbar.
                        session.close()
                    }
                }
                return
            }
        }
    }

    var pointer by remember { mutableStateOf<IntOffset?>(null) }
    Box(
        Modifier.onGloballyPositioned { pointer = session.provider.position(it).round() },
        // The pointer is measured from the left even when the menu opens to the left in RTL.
        contentAlignment = AbsoluteAlignment.TopLeft,
    ) {
        val offset = pointer ?: return@Box
        Box(Modifier.absoluteOffset { offset }) {
            WorkspaceMenu(
                expanded = true,
                items = items,
                close = session::close,
                separatorsBefore = separators,
                alignment = Alignment.Start,
            )
        }
    }
}

// Foundation supplies Android actionMode*Drawable theme attributes for its built-in actions.
private fun Resources.Theme.actionIcon(id: Int): Int? {
    if (id == Resources.ID_NULL) return null
    val value = TypedValue()
    return if (resolveAttribute(id, value, true)) value.resourceId.takeIf { it != 0 } else null
}
