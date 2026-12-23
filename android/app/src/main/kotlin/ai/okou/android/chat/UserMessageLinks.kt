package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import androidx.compose.foundation.text.selection.SelectionState
import okhttp3.HttpUrl.Companion.toHttpUrl

// The first visit can open the signed-in directory by ID without loading it here.
// A denied directory also has a null list, but must leave the reference inert.
internal fun RemoteDeviceDirectoryUiState.allowsComputerLink(deviceId: String): Boolean =
    directoryFailure != RemoteDeviceReadFailure.Unavailable &&
        devices?.any { it.id.equals(deviceId, ignoreCase = true) } != false

internal class UserMessageActions(
    val context: ConversationActionContext,
    val links: ConversationLinkActions,
    val artifacts: ChatArtifactActions?,
    val canInvoke: () -> Boolean = { true },
    val canOpenReference: (HistoryInlineReference) -> Boolean,
) {
    fun canOpen(target: UserMessageLink): Boolean =
        when (target) {
            is UserMessageLink.Url -> links.canOpen(target.link)
            is UserMessageLink.Reference -> {
                val item = target.item
                links.canOpenNonMail &&
                    canOpenReference(item) &&
                    when (item) {
                        is HistoryInlineReference.Chat ->
                            links.canOpenTrigger(
                                ConversationLink.Chat(item.threadId.lowercase(), null),
                            )
                        is HistoryInlineReference.Artifact -> artifacts != null
                        is HistoryInlineReference.Project,
                        is HistoryInlineReference.Computer -> true
                        else -> false
                    }
            }
        }

    fun open(target: UserMessageLink) {
        if (!canInvoke() || !canOpen(target)) return
        val key = target.key
        when (target) {
            is UserMessageLink.Url -> links.open(target.link, key)
            is UserMessageLink.Reference ->
                when (val item = target.item) {
                    is HistoryInlineReference.Chat ->
                        links.open(ConversationLink.Chat(item.threadId.lowercase(), null), key)
                    is HistoryInlineReference.Artifact ->
                        artifacts?.open?.invoke(item.artifactId.lowercase(), "link/$key")
                    is HistoryInlineReference.Project ->
                        links.open(webPage("projects/${item.projectId.lowercase()}"), key)
                    is HistoryInlineReference.Computer ->
                        links.open(
                            webPage(
                                "computers?scope=remote-control&remoteDevice=${item.deviceId.lowercase()}",
                            ),
                            key,
                        )
                    else -> Unit
                }
        }
    }

    private fun webPage(path: String) =
        ConversationLink.Web("${BuildConfig.WEB_ORIGIN.trimEnd('/')}/$path".toHttpUrl())
}

internal class UserMessageLinks(
    val actions: UserMessageActions,
    private val targets: Map<String, List<UserMessageLink>>,
    private val selection: SelectionState,
    private val prefix: String,
) {
    operator fun get(index: Int) = targets["$prefix/$index"].orEmpty()

    fun note(index: Int) = UserMessageLinks(actions, targets, selection, "$prefix/$index")

    fun open(target: UserMessageLink) {
        // A long press selects text before the link receives the final pointer up.
        if (selection.selectedTexts.isEmpty()) actions.open(target)
    }
}

internal sealed interface UserMessageLink {
    val key: String

    data class Reference(override val key: String, val item: HistoryInlineReference) :
        UserMessageLink

    data class Url(
        override val key: String,
        val start: Int,
        val end: Int,
        val link: ConversationLink,
    ) : UserMessageLink
}
