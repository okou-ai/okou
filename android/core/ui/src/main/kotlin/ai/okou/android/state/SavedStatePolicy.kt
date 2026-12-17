package ai.okou.android.state

import android.os.Bundle
import android.os.Parcel

/** Headroom below the shared Binder limit; not an allowance for document size or other IPC. */
object SavedStatePolicy {
    const val ACTIVITY_BYTES = 50_000
    const val CONVERSATION_STATES = 32
    const val FOR_YOU_CARD_STATES = 5

    fun verify(state: Bundle) {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(state)
            val bytes = parcel.dataSize()
            if (bytes >= ACTIVITY_BYTES) throw SavedStateBudgetExceeded(bytes)
        } finally {
            parcel.recycle()
        }
    }
}

class SavedStateBudgetExceeded(val bytes: Int) :
    IllegalStateException(
        "Activity saved state is $bytes bytes; budget is less than " +
            "${SavedStatePolicy.ACTIVITY_BYTES} bytes. " +
            "Keep documents in their data owner and bound presentation history.",
    )
