package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant9
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant9Type

internal fun ChatAttachmentReference.part() =
    SendRequestVariant1UserMessagePartsItemVariant9(
        SendRequestVariant1UserMessagePartsItemVariant9Type.FILE,
        id,
        filename,
        contentType,
    )
