package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactKind
import androidx.compose.runtime.Immutable
import okio.ByteString.Companion.encodeUtf8

/** A result as written in a reply. Its link may carry a fragment omitted from its identity. */
@Immutable
data class ReplyArtifact(
    val link: String,
    val title: String,
    val identity: String,
    val kind: ArtifactKind,
    val defaultTitle: String,
) {
    // A different occurrence may own the footer. Never put a capability URL in a focus key.
    val focusId = identity.encodeUtf8().sha256().hex()

    fun turnFocusKey(turnKey: String): String = turnCardFocusKey(turnKey, focusId)
}

fun turnCardFocusKey(turnKey: String, focusId: String): String = "$turnKey/artifact/$focusId"
