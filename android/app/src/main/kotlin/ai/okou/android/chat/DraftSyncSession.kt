package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import kotlinx.serialization.json.JsonObject

/** One per server draft, shared by Home and Project. Only the journal survives process death. */
internal class DraftSyncSession {
    private data class Submission(val eventId: String, val localRevision: Long)

    private var submission: Submission? = null
    private var patchBase: ComposerDraft? = null
    var readable = false

    fun loaded(document: ComposerDraft) {
        readable = true
        patchBase = document.takeUnless { it["sync"] is JsonObject }
    }

    // A restored signed snapshot can identify a submission before the first refresh finishes.
    // Without one, only a successful read establishes that this target uses PATCH.
    private fun protocol(draft: EditableComposerDraft) =
        when {
            draft.sync != null -> Protocol.Signed
            patchBase != null -> Protocol.Patch
            else -> Protocol.Unread
        }

    private enum class Protocol {
        Unread,
        Patch,
        Signed,
    }

    fun submit(draft: EditableComposerDraft, eventId: String): EditableComposerDraft {
        submission =
            if (protocol(draft) == Protocol.Unread) null else Submission(eventId, draft.revision)
        return draft.cleared()
    }

    fun retry(draft: EditableComposerDraft, eventId: String): EditableComposerDraft {
        val original = submission ?: return draft
        if (original.eventId != eventId) return draft
        if (original.localRevision == draft.revision) return draft.cleared()
        submission = null
        return draft
    }

    fun read(
        local: EditableComposerDraft,
        remote: EditableDraftContent,
        document: ComposerDraft,
        pendingEventId: String?,
    ): EditableComposerDraft {
        val snapshot = document["sync"] as? JsonObject
        // PATCH has no version. Compare the last acknowledged body, including bindings and
        // uploads. messageParts normalizes computer mentions projected as text by the read API.
        val sameBase =
            if (snapshot != null) local.sync == snapshot
            else
                patchBase?.let {
                    it["draftAttachments"] == document["draftAttachments"] &&
                        it.messageParts() == document.messageParts()
                } == true
        loaded(document)
        if (!sameBase) submission = null
        if (local.dirty) {
            return local.copy(
                sync = document.syncForEdit(local),
                resetAfterSend = sameBase && local.resetAfterSend,
            )
        }
        if (sameBase && local.resetAfterSend) return local
        if (pendingEventId != null && submission?.eventId == pendingEventId) return local
        return local.copy(resetAfterSend = false).refreshed(remote, snapshot)
    }

    fun restore(
        original: EditableComposerDraft,
        current: EditableComposerDraft,
    ): EditableComposerDraft {
        submission = null
        return original
            .mergeRejectedWith(current)
            .copy(
                dirty = true,
                revision = current.revision + 1,
                sync = current.sync,
                resetAfterSend = current.resetAfterSend,
            )
    }

    fun settle(
        draft: EditableComposerDraft,
        eventId: String,
        accepted: Boolean,
        moved: Boolean,
    ): EditableComposerDraft {
        val remaining = if (moved) draft.cleared() else draft
        val original = submission ?: return remaining
        if (original.eventId != eventId) return remaining
        val edited = original.localRevision != draft.revision
        if (accepted || edited) submission = null
        return if (accepted) remaining.copy(resetAfterSend = true) else remaining
    }

    enum class Write {
        Patch,
        Save,
        Reset,
    }

    fun write(draft: EditableComposerDraft, sending: Boolean): Write? {
        if (!draft.needsSave) return null
        if (draft.resetAfterSend && draft.sync != null) return Write.Reset
        if (sending) return null
        return when (protocol(draft)) {
            Protocol.Unread -> null
            Protocol.Patch -> Write.Patch
            Protocol.Signed -> Write.Save
        }
    }

    // A save can finish during a send or after a subsequent edit. Its snapshot advances the
    // base of the current draft, but only the work acknowledged by this receipt is complete.
    fun saved(
        current: EditableComposerDraft,
        sent: EditableComposerDraft,
        snapshot: JsonObject?,
    ): EditableComposerDraft {
        if (snapshot == null) {
            patchBase = sent.draftDocument()
            return if (current == sent) current.copy(dirty = false, resetAfterSend = false)
            else current
        }
        val edited = current.revision != sent.revision
        return current.copy(
            sync = snapshot,
            resetAfterSend = current.resetAfterSend && !sent.resetAfterSend,
            dirty = current.dirty && (edited || (sent.resetAfterSend && current.hasContent)),
        )
    }
}
