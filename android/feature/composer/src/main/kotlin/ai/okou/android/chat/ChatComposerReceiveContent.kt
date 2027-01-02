package ai.okou.android.chat

import ai.okou.android.share.isExternalContentCandidate
import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume

internal data class ReceivedClip(val mimeHint: String?, val permissionRetainer: Any?)

internal data class IncomingAttachmentSource(val uri: Uri, val clip: ReceivedClip? = null)

internal data class ClipDataPartition(
    val attachments: List<IncomingAttachmentSource>,
    val consumedItemIndices: Set<Int>,
)

@OptIn(ExperimentalFoundationApi::class)
internal data class ReceivedContentPartition(
    val attachments: List<IncomingAttachmentSource>,
    val remaining: TransferableContent?,
)

@OptIn(ExperimentalFoundationApi::class)
internal fun partitionReceivedContent(
    packageName: String,
    content: TransferableContent,
): ReceivedContentPartition {
    val partition =
        partitionReceivedClipData(
            packageName = packageName,
            clipData = content.clipEntry.clipData,
            permissionRetainer = content.platformTransferableContent,
        )
    if (partition.attachments.isEmpty()) return ReceivedContentPartition(emptyList(), content)
    var index = 0
    val remaining = content.consume { (index++) in partition.consumedItemIndices }
    return ReceivedContentPartition(partition.attachments, remaining)
}

internal fun partitionReceivedClipData(
    packageName: String,
    clipData: ClipData,
    permissionRetainer: Any? = null,
): ClipDataPartition {
    val itemCount = clipData.itemCount
    if (itemCount <= 0) return ClipDataPartition(emptyList(), emptySet())

    // Compose needs the text remainder now. The draft read validates candidates before use.
    val candidates = mutableListOf<Uri>()
    val consumedItemIndices = mutableSetOf<Int>()
    var hasClipText = false
    var hasOtherNonTextItem = false

    for (index in 0 until itemCount) {
        val item = clipData.getItemAt(index)
        if (item.hasAnyClipText()) hasClipText = true
        val uri = item.uri
        if (uri == null || item.intent != null || !uri.isExternalContentCandidate(packageName)) {
            if (uri != null || item.intent != null) hasOtherNonTextItem = true
            continue
        }

        candidates += uri
        if (!item.hasDistinctPlainText(uri)) {
            consumedItemIndices += index
        }
    }

    if (candidates.isEmpty()) return ClipDataPartition(emptyList(), emptySet())

    val clipMimeHint =
        if (candidates.size == 1 && !hasOtherNonTextItem) {
            resolveClipDescriptionMimeHint(clipData.description, hasClipText)
        } else null
    val clip = ReceivedClip(clipMimeHint, permissionRetainer)
    val attachments = candidates.map { IncomingAttachmentSource(it, clip) }
    return ClipDataPartition(attachments, consumedItemIndices)
}

private val ClipTransportMimeTypes =
    setOf(
        ClipDescription.MIMETYPE_TEXT_URILIST,
        ClipDescription.MIMETYPE_TEXT_INTENT,
    )

private fun ClipData.Item.hasAnyClipText(): Boolean =
    !text.isNullOrEmpty() || !htmlText.isNullOrEmpty()

private fun ClipData.Item.hasDistinctPlainText(uri: Uri? = null): Boolean {
    val plain = text
    return !plain.isNullOrEmpty() && (uri == null || plain.toString() != uri.toString())
}

private fun resolveClipDescriptionMimeHint(
    description: ClipDescription,
    hasClipText: Boolean,
): String? {
    val concrete = linkedSetOf<String>()
    for (index in 0 until description.mimeTypeCount) {
        val mime = description.getMimeType(index).toConcreteMimeType() ?: continue
        if (mime in ClipTransportMimeTypes) continue
        if (
            hasClipText &&
                (mime == ClipDescription.MIMETYPE_TEXT_PLAIN ||
                    mime == ClipDescription.MIMETYPE_TEXT_HTML)
        ) {
            continue
        }
        concrete += mime
    }
    return concrete.singleOrNull()
}
