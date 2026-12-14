package ai.okou.android.chat

import ai.okou.android.api.ApiFailure

fun requireChatWire(valid: Boolean) {
    if (!valid) throw ApiFailure.IncompatibleResponse()
}

data class HistoryCursor(val eventId: String? = null, val seqId: Long = 0) {
    fun validate() =
        requireChatWire((eventId == null && seqId == 0L) || (eventId != null && seqId > 0))
}
