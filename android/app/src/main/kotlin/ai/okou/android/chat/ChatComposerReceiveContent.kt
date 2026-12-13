package ai.okou.android.chat

import ai.okou.android.share.isAllowedSharedUri
import ai.okou.android.share.ownProviderAuthorities
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume

internal data class IncomingAttachmentSource(
    val uri: Uri,
    val clipMimeHint: String? = null,
    val permissionRetainer: Any? = null,
)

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
    context: Context,
    content: TransferableContent,
    ownAuthorities: Set<String> = ownProviderAuthorities(context),
): ReceivedContentPartition {
    val partition =
        partitionReceivedClipData(
            context = context,
            clipData = content.clipEntry.clipData,
            permissionRetainer = content.platformTransferableContent,
            ownAuthorities = ownAuthorities,
        )
    if (partition.attachments.isEmpty()) return ReceivedContentPartition(emptyList(), content)
    var index = 0
    val remaining = content.consume { (index++) in partition.consumedItemIndices }
    return ReceivedContentPartition(partition.attachments, remaining)
}

internal fun partitionReceivedClipData(
    context: Context,
    clipData: ClipData,
    permissionRetainer: Any? = null,
    ownAuthorities: Set<String> = ownProviderAuthorities(context),
): ClipDataPartition {
    val itemCount = clipData.itemCount
    if (itemCount <= 0) return ClipDataPartition(emptyList(), emptySet())

    val resolver = context.contentResolver
    val acceptedUris = mutableListOf<Uri>()
    val consumedItemIndices = mutableSetOf<Int>()
    var hasUnconsumedText = false
    var hasOtherNonTextItem = false

    for (index in 0 until itemCount) {
        val item = clipData.getItemAt(index)
        val uri = item.uri
        if (
            uri == null || item.intent != null || !isAllowedSharedUri(context, uri, ownAuthorities)
        ) {
            if (item.hasDistinctText(uri)) hasUnconsumedText = true
            if (uri != null || item.intent != null) hasOtherNonTextItem = true
            continue
        }

        val rawType =
            try {
                resolver.getType(uri)
            } catch (_: SecurityException) {
                if (item.hasDistinctText(uri)) hasUnconsumedText = true
                hasOtherNonTextItem = true
                continue
            } catch (_: IllegalArgumentException) {
                if (item.hasDistinctText(uri)) hasUnconsumedText = true
                hasOtherNonTextItem = true
                continue
            }

        if (rawType.isCursorMimeType()) {
            val streamTypes =
                try {
                    resolver.getStreamTypes(uri, "*/*").orEmpty()
                } catch (_: SecurityException) {
                    emptyArray()
                } catch (_: IllegalArgumentException) {
                    emptyArray()
                }
            if (streamTypes.none { it.toConcreteMimeType() != null }) {
                if (item.hasDistinctText(uri)) hasUnconsumedText = true
                hasOtherNonTextItem = true
                continue
            }
        }

        acceptedUris += uri
        if (item.hasDistinctText(uri)) {
            hasUnconsumedText = true
        } else {
            consumedItemIndices += index
        }
    }

    if (acceptedUris.isEmpty()) return ClipDataPartition(emptyList(), emptySet())

    val clipMimeHint =
        if (acceptedUris.size == 1 && !hasOtherNonTextItem) {
            resolveClipDescriptionMimeHint(clipData.description, hasUnconsumedText)
        } else null
    val attachments = acceptedUris.map { uri ->
        IncomingAttachmentSource(
            uri = uri,
            clipMimeHint = clipMimeHint,
            permissionRetainer = permissionRetainer,
        )
    }
    return ClipDataPartition(attachments, consumedItemIndices)
}

private fun ClipData.Item.hasDistinctText(uri: Uri? = null): Boolean {
    val plain = text
    if (!plain.isNullOrEmpty() && (uri == null || plain.toString() != uri.toString())) {
        return true
    }
    val html = htmlText
    return !html.isNullOrEmpty() && (uri == null || html != uri.toString())
}

private fun resolveClipDescriptionMimeHint(
    description: ClipDescription,
    hasUnconsumedText: Boolean,
): String? {
    val concrete = linkedSetOf<String>()
    for (index in 0 until description.mimeTypeCount) {
        val mime = description.getMimeType(index).toConcreteMimeType() ?: continue
        if (hasUnconsumedText && (mime == "text/plain" || mime == "text/html")) continue
        concrete += mime
    }
    return concrete.singleOrNull()
}
