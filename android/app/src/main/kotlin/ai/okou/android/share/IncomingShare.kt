package ai.okou.android.share

import ai.okou.android.chat.isBlankWebDraft
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class IncomingShare(
    val id: String = UUID.randomUUID().toString(),
    val text: String = "",
    val uris: List<Uri> = emptyList(),
)

/** Process-scoped handoff for validated external share intents awaiting an active workspace. */
class IncomingShareInbox {
    private val mutable = MutableStateFlow<List<IncomingShare>>(emptyList())
    val pending: StateFlow<List<IncomingShare>> = mutable.asStateFlow()

    fun submit(share: IncomingShare) {
        mutable.update { it + share }
    }

    fun consume(id: String): IncomingShare? {
        while (true) {
            val current = mutable.value
            val index = current.indexOfFirst { it.id == id }
            if (index < 0) return null
            val removed = current[index]
            val remaining = current.filterIndexed { i, _ -> i != index }
            if (mutable.compareAndSet(current, remaining)) return removed
        }
    }

    fun clear() {
        mutable.value = emptyList()
    }
}

internal fun extractIncomingShare(context: Context, intent: Intent?): IncomingShare? {
    if (intent == null) return null
    val action = intent.action
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null

    val rawUris = extractRawStreamUris(intent, action)
    val ownAuthorities = ownProviderAuthorities(context)
    val validUris = rawUris.filter { isAllowedSharedUri(context, it, ownAuthorities) }

    val extraText =
        safeCharSequenceExtra(intent, Intent.EXTRA_TEXT)
            ?: if (action == Intent.ACTION_SEND_MULTIPLE) {
                safeCharSequenceListExtra(intent, Intent.EXTRA_TEXT)
            } else {
                null
            }
    val clipText = if (extraText == null) extractClipText(intent.clipData) else null
    val rawText = extraText ?: clipText.orEmpty()

    val extraSubject =
        safeCharSequenceExtra(intent, Intent.EXTRA_SUBJECT)?.trim()?.takeIf {
            !it.isBlankWebDraft()
        }
    val extraTitle =
        if (rawUris.isEmpty()) {
            safeCharSequenceExtra(intent, Intent.EXTRA_TITLE)?.trim()?.takeIf {
                !it.isBlankWebDraft()
            }
        } else {
            null
        }
    val subject = extraSubject ?: extraTitle

    val text =
        when {
            !rawText.isBlankWebDraft() ->
                if (subject != null && !rawText.contains(subject, ignoreCase = true)) {
                    "$subject\n$rawText"
                } else {
                    rawText
                }
            rawUris.isEmpty() && extraSubject != null -> extraSubject
            else -> ""
        }

    if (text.isBlankWebDraft() && validUris.isEmpty()) return null
    return IncomingShare(text = text, uris = validUris)
}

private fun extractRawStreamUris(intent: Intent, action: String): List<Uri> = buildList {
    try {
        when (action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let(::add)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(
                        intent,
                        Intent.EXTRA_STREAM,
                        Uri::class.java,
                    )
                    ?.filterNotNull()
                    ?.let(::addAll)
            }
        }
    } catch (_: RuntimeException) {
        // Ignore malformed external Parcelable extras.
    }
    try {
        val clip = intent.clipData
        if (clip != null) {
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index)?.uri?.let(::add)
            }
        }
    } catch (_: RuntimeException) {
        // Ignore malformed external ClipData items.
    }
}
    .distinct()

private fun extractClipText(clip: ClipData?): String? {
    if (clip == null) return null
    return try {
        buildList {
                for (index in 0 until clip.itemCount) {
                    val itemText = clip.getItemAt(index)?.text?.toString()
                    if (itemText != null && !itemText.isBlankWebDraft()) add(itemText)
                }
            }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n")
    } catch (_: RuntimeException) {
        null
    }
}

private fun safeCharSequenceExtra(intent: Intent, name: String): String? =
    try {
        intent.getCharSequenceExtra(name)?.toString()
    } catch (_: RuntimeException) {
        null
    }

private fun safeCharSequenceListExtra(intent: Intent, name: String): String? =
    try {
        intent
            .getCharSequenceArrayListExtra(name)
            ?.mapNotNull { it?.toString()?.takeUnless(String::isBlankWebDraft) }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("\n")
    } catch (_: RuntimeException) {
        null
    }
