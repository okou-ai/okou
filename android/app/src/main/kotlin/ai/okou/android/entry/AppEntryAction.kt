package ai.okou.android.entry

import ai.okou.android.MainActivity
import android.content.Context
import android.content.Intent
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val UUID_HEX = "[0-9a-fA-F]"
private val EntryUuidPattern =
    Regex(
        "$UUID_HEX{8}-$UUID_HEX{4}-[1-8]$UUID_HEX{3}-[89abAB]$UUID_HEX{3}-$UUID_HEX{12}|" +
            "00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff",
    )

private const val MAX_ENTRY_IDENTIFIER_LENGTH = 512

const val ACTION_ENTRY_NEW_CHAT = "ai.okou.android.action.ENTRY_NEW_CHAT"
const val ACTION_ENTRY_VOICE_INPUT = "ai.okou.android.action.ENTRY_VOICE_INPUT"
const val ACTION_ENTRY_TAKE_PHOTO = "ai.okou.android.action.ENTRY_TAKE_PHOTO"
const val ACTION_ENTRY_PICK_PHOTOS = "ai.okou.android.action.ENTRY_PICK_PHOTOS"
const val ACTION_ENTRY_PICK_FILES = "ai.okou.android.action.ENTRY_PICK_FILES"
const val ACTION_ENTRY_SEARCH = "ai.okou.android.action.ENTRY_SEARCH"
const val ACTION_ENTRY_OPEN_CHAT = "ai.okou.android.action.ENTRY_OPEN_CHAT"

const val EXTRA_ENTRY_USER_ID = "ai.okou.android.extra.ENTRY_USER_ID"
const val EXTRA_ENTRY_WORKSPACE_ID = "ai.okou.android.extra.ENTRY_WORKSPACE_ID"
const val EXTRA_ENTRY_THREAD_ID = "ai.okou.android.extra.ENTRY_THREAD_ID"

private val AllEntryActions =
    setOf(
        ACTION_ENTRY_NEW_CHAT,
        ACTION_ENTRY_VOICE_INPUT,
        ACTION_ENTRY_TAKE_PHOTO,
        ACTION_ENTRY_PICK_PHOTOS,
        ACTION_ENTRY_PICK_FILES,
        ACTION_ENTRY_SEARCH,
        ACTION_ENTRY_OPEN_CHAT,
    )

sealed interface AppEntryAction {
    data object NewChat : AppEntryAction

    data object VoiceInput : AppEntryAction

    data object TakePhoto : AppEntryAction

    data object PickPhotos : AppEntryAction

    data object PickFiles : AppEntryAction

    data object Search : AppEntryAction

    data class OpenChat(
        val userId: String,
        val workspaceId: String,
        val threadId: String,
    ) : AppEntryAction
}

val AppEntryAction.targetsNewChat: Boolean
    get() =
        when (this) {
            AppEntryAction.NewChat,
            AppEntryAction.VoiceInput,
            AppEntryAction.TakePhoto,
            AppEntryAction.PickPhotos,
            AppEntryAction.PickFiles -> true
            AppEntryAction.Search,
            is AppEntryAction.OpenChat -> false
        }

enum class PendingComposerEntryKind {
    FocusInput,
    StartVoice,
    TakePhoto,
    PickPhotos,
    PickFiles,
}

data class PendingComposerEntry(
    val id: String,
    val kind: PendingComposerEntryKind,
)

fun AppEntryAction.toComposerEntryKind(): PendingComposerEntryKind? =
    when (this) {
        AppEntryAction.NewChat -> PendingComposerEntryKind.FocusInput
        AppEntryAction.VoiceInput -> PendingComposerEntryKind.StartVoice
        AppEntryAction.TakePhoto -> PendingComposerEntryKind.TakePhoto
        AppEntryAction.PickPhotos -> PendingComposerEntryKind.PickPhotos
        AppEntryAction.PickFiles -> PendingComposerEntryKind.PickFiles
        AppEntryAction.Search,
        is AppEntryAction.OpenChat -> null
    }

data class AppEntryRequest(
    val id: String = UUID.randomUUID().toString(),
    val action: AppEntryAction,
)

/**
 * Process-scoped handoff for validated external launcher shortcut, Quick Settings tile, and widget
 * entry requests. Kept out of Activity SavedState to honor SavedStatePolicy and avoid replaying
 * stale intents across recreation.
 */
class AppEntryInbox {
    private val mutable = MutableStateFlow<AppEntryRequest?>(null)
    val pending: StateFlow<AppEntryRequest?> = mutable.asStateFlow()

    fun submit(request: AppEntryRequest) {
        mutable.value = request
    }

    fun consume(id: String): AppEntryRequest? {
        while (true) {
            val current = mutable.value ?: return null
            if (current.id != id) return null
            if (mutable.compareAndSet(current, null)) return current
        }
    }

    fun clearIfId(id: String) {
        consume(id)
    }

    fun clearUnlessUser(userId: String) {
        while (true) {
            val current = mutable.value ?: return
            val openChat = current.action as? AppEntryAction.OpenChat ?: return
            if (openChat.userId == userId) return
            if (mutable.compareAndSet(current, null)) return
        }
    }

    fun clearOpenChat() {
        while (true) {
            val current = mutable.value ?: return
            if (current.action !is AppEntryAction.OpenChat) return
            if (mutable.compareAndSet(current, null)) return
        }
    }

    fun clear() {
        mutable.value = null
    }
}

/** Gives the workspace controls for the one entry request presented to them. */
class WorkspaceAppEntry(
    val request: AppEntryRequest,
    private val inbox: AppEntryInbox,
) {
    fun cancel() = inbox.clearIfId(request.id)

    fun consume(): AppEntryRequest? = inbox.consume(request.id)
}

fun buildAppEntryIntent(context: Context, action: AppEntryAction): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        when (action) {
            AppEntryAction.NewChat -> setAction(ACTION_ENTRY_NEW_CHAT)
            AppEntryAction.VoiceInput -> setAction(ACTION_ENTRY_VOICE_INPUT)
            AppEntryAction.TakePhoto -> setAction(ACTION_ENTRY_TAKE_PHOTO)
            AppEntryAction.PickPhotos -> setAction(ACTION_ENTRY_PICK_PHOTOS)
            AppEntryAction.PickFiles -> setAction(ACTION_ENTRY_PICK_FILES)
            AppEntryAction.Search -> setAction(ACTION_ENTRY_SEARCH)
            is AppEntryAction.OpenChat -> {
                setAction(ACTION_ENTRY_OPEN_CHAT)
                putExtra(EXTRA_ENTRY_USER_ID, action.userId)
                putExtra(EXTRA_ENTRY_WORKSPACE_ID, action.workspaceId)
                putExtra(EXTRA_ENTRY_THREAD_ID, action.threadId)
            }
        }
    }

fun extractAppEntryRequest(intent: Intent?): AppEntryRequest? {
    if (intent == null) return null
    if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val action =
        when (intent.action) {
            ACTION_ENTRY_NEW_CHAT -> AppEntryAction.NewChat
            ACTION_ENTRY_VOICE_INPUT -> AppEntryAction.VoiceInput
            ACTION_ENTRY_TAKE_PHOTO -> AppEntryAction.TakePhoto
            ACTION_ENTRY_PICK_PHOTOS -> AppEntryAction.PickPhotos
            ACTION_ENTRY_PICK_FILES -> AppEntryAction.PickFiles
            ACTION_ENTRY_SEARCH -> AppEntryAction.Search
            ACTION_ENTRY_OPEN_CHAT -> extractOpenChatAction(intent) ?: return null
            else -> return null
        }
    return AppEntryRequest(action = action)
}

fun clearAppEntryExtras(intent: Intent?) {
    if (intent == null) return
    try {
        if (intent.action in AllEntryActions) {
            intent.action = null
        }
        intent.removeExtra(EXTRA_ENTRY_USER_ID)
        intent.removeExtra(EXTRA_ENTRY_WORKSPACE_ID)
        intent.removeExtra(EXTRA_ENTRY_THREAD_ID)
    } catch (_: RuntimeException) {
        // Ignore malformed external intent extras.
    }
}

private fun extractOpenChatAction(intent: Intent): AppEntryAction.OpenChat? {
    val userId = safeStringExtra(intent, EXTRA_ENTRY_USER_ID) ?: return null
    val workspaceId = safeStringExtra(intent, EXTRA_ENTRY_WORKSPACE_ID) ?: return null
    val threadId = safeStringExtra(intent, EXTRA_ENTRY_THREAD_ID) ?: return null
    if (
        userId.length > MAX_ENTRY_IDENTIFIER_LENGTH ||
            workspaceId.length > MAX_ENTRY_IDENTIFIER_LENGTH ||
            !EntryUuidPattern.matches(threadId)
    ) {
        return null
    }
    return AppEntryAction.OpenChat(
        userId = userId,
        workspaceId = workspaceId,
        threadId = threadId,
    )
}

private fun safeStringExtra(intent: Intent, name: String): String? =
    try {
        intent.getStringExtra(name)?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: RuntimeException) {
        null
    }
