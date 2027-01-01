package ai.okou.android.entry

import ai.okou.android.R
import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

class AndroidDynamicShortcutStore(
    private val context: Context,
    private val applyShortcuts: (List<ShortcutInfoCompat>) -> Boolean = {
        ShortcutManagerCompat.setDynamicShortcuts(context, it)
    },
    private val removeAllShortcuts: () -> Unit = {
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
    },
    private val readShortcuts: () -> List<ShortcutInfoCompat> = {
        ShortcutManagerCompat.getDynamicShortcuts(context)
    },
) : DynamicShortcutStore {
    override fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean {
        val shortcuts = entries.mapIndexed { index, entry ->
            ShortcutInfoCompat.Builder(context, "chat_${entry.threadId}")
                .setShortLabel(entry.title)
                .setLongLabel(entry.title)
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_chat))
                .setIntent(
                    buildAppEntryIntent(
                        context,
                        AppEntryAction.OpenChat(
                            userId = entry.userId,
                            workspaceId = entry.workspaceId,
                            threadId = entry.threadId,
                        ),
                    ),
                )
                .setRank(index)
                .build()
        }
        return try {
            applyShortcuts(shortcuts)
        } catch (_: RuntimeException) {
            // Best-effort launcher IPC must never disrupt foreground workspace work.
            false
        }
    }

    override fun clear(): Boolean =
        try {
            removeAllShortcuts()
            true
        } catch (_: RuntimeException) {
            // Best-effort launcher IPC must never disrupt sign-out or workspace teardown.
            false
        }

    override fun clearIfMismatch(userId: String, workspaceId: String): Boolean {
        val existing =
            try {
                readShortcuts()
            } catch (_: RuntimeException) {
                return false
            }
        if (existing.isEmpty()) return false
        val mismatched = existing.any { shortcut ->
            val action =
                extractAppEntryRequest(shortcut.intents.lastOrNull())?.action
                    as? AppEntryAction.OpenChat
            action == null || action.userId != userId || action.workspaceId != workspaceId
        }
        if (!mismatched) return false
        return clear()
    }
}
