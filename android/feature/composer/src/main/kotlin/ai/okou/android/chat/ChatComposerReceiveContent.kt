package ai.okou.android.chat

import ai.okou.android.share.SharedContentUriPolicy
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
    val providerMimeProbe: ProviderMimeProbe? = null,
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
): ReceivedContentPartition {
    val partition =
        partitionReceivedClipData(
            context = context,
            clipData = content.clipEntry.clipData,
            permissionRetainer = content.platformTransferableContent,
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
): ClipDataPartition {
    val itemCount = clipData.itemCount
    if (itemCount <= 0) return ClipDataPartition(emptyList(), emptySet())

    val resolver = context.contentResolver
    val uriPolicy = SharedContentUriPolicy(context)
    val accepted = mutableListOf<Pair<Uri, ProviderMimeProbe>>()
    val consumedItemIndices = mutableSetOf<Int>()
    var hasClipText = false
    var hasOtherNonTextItem = false

    for (index in 0 until itemCount) {
        val item = clipData.getItemAt(index)
        if (item.hasAnyClipText()) hasClipText = true
        val uri = item.uri
        if (uri == null || item.intent != null || !uriPolicy.allows(uri)) {
            if (uri != null || item.intent != null) hasOtherNonTextItem = true
            continue
        }

        val rawType =
            try {
                resolver.getType(uri)
            } catch (_: SecurityException) {
                hasOtherNonTextItem = true
                continue
            } catch (_: IllegalArgumentException) {
                hasOtherNonTextItem = true
                continue
            }

        var streamTypes: List<String>? = null
        if (rawType.isCursorMimeType()) {
            val probedStreamTypes =
                try {
                    resolver.getStreamTypes(uri, "*/*").orEmpty()
                } catch (_: SecurityException) {
                    emptyArray()
                } catch (_: IllegalArgumentException) {
                    emptyArray()
                }
            if (probedStreamTypes.none { it.toConcreteMimeType() != null }) {
                hasOtherNonTextItem = true
                continue
            }
            streamTypes = probedStreamTypes.toList()
        }

        accepted += uri to ProviderMimeProbe(rawType, streamTypes)
        if (!item.hasDistinctPlainText(uri)) {
            consumedItemIndices += index
        }
    }

    if (accepted.isEmpty()) return ClipDataPartition(emptyList(), emptySet())

    val clipMimeHint =
        if (accepted.size == 1 && !hasOtherNonTextItem) {
            resolveClipDescriptionMimeHint(clipData.description, hasClipText)
        } else null
    val attachments = accepted.map { (uri, providerMimeProbe) ->
        IncomingAttachmentSource(
            uri = uri,
            clipMimeHint = clipMimeHint,
            permissionRetainer = permissionRetainer,
            providerMimeProbe = providerMimeProbe,
        )
    }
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
