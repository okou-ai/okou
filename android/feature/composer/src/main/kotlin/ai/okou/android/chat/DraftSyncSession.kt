package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.DraftReceipt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** One per server draft, shared by Home and Project. Only the journal survives process death. */
class DraftSyncSession(private val isThread: Boolean = false) {
    private data class Submission(val eventId: String, val localRevision: Long)

    private var submission: Submission? = null
    private var patchBase: ComposerDraft? = null
    private var unconfirmedPatch: Write.Patch? = null
    private var lastAcceptedEventId: String? = null
    var readable = false

    private fun loaded(document: ComposerDraft) {
        pendingPatch(null)
        patchBase = document.takeUnless { it["sync"] is JsonObject }
    }

    fun pendingPatch(write: Write.Patch?) {
        unconfirmedPatch = write
        readable = write == null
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

    fun isSubmitting(eventId: String) = submission?.eventId == eventId

    // PATCH has no version. Include bindings and uploads, normalizing computer mentions
    // projected as text by the read API.
    private fun ComposerDraft.matches(document: ComposerDraft) =
        this["draftAttachments"] == document["draftAttachments"] &&
            messageParts() == document.messageParts()

    fun read(
        current: EditableComposerDraft,
        document: ComposerDraft,
        pendingEventId: String?,
        suggestion: ComposerDraft? = null,
    ): EditableComposerDraft? {
        val snapshot = document["sync"] as? JsonObject
        // A read can confirm a PATCH whose response was lost, even after a second send.
        val confirmed = unconfirmedPatch?.takeIf {
            snapshot == null && it.draft.draftDocument().matches(document)
        }
        val local = if (confirmed == null) current else current.acknowledged(confirmed)
        val sameBase =
            if (snapshot != null) local.sync == snapshot
            else confirmed != null || patchBase?.matches(document) == true
        // Sending frees the editor. Even after rejection, a refresh of the same baseline
        // can read the handoff we already loaded, without adopting unrelated hidden parts.
        val remote =
            if (suggestion != null || local.structuredParts != null || sameBase)
                document.structuredContent()
            else document.editableContent()
        if (remote == null) return null
        val submitted =
            local.resetAfterSend || pendingEventId != null && isSubmitting(pendingEventId)
        // An edit started in a blank thread editor is independent of the incoming draft.
        // Diffing both against the submitted text can delete characters from both.
        val independentInput = isThread && snapshot != null && (submitted || local.sync == null)
        // A forwarded document still requires an explicit handoff before it can be combined.
        val separateEdits =
            local.dirty &&
                !sameBase &&
                local.structuredParts == null &&
                (independentInput || remote.structuredParts != null)
        val useRemote = separateEdits || (!local.dirty && !(submitted && sameBase))
        val destination =
            when {
                separateEdits ->
                    EditableComposerDraft(revision = local.revision).refreshed(remote, snapshot)
                useRemote -> local.copy(resetAfterSend = false).refreshed(remote, snapshot)
                else ->
                    local.copy(
                        sync = document.syncForEdit(local),
                        resetAfterSend = sameBase && local.resetAfterSend,
                    )
            }
        val updated =
            when {
                suggestion != null ->
                    destination.prependSuggestion(
                        suggestion,
                        if (useRemote) document.messageParts() else null,
                        local.takeIf { separateEdits },
                    ) ?: return null
                separateEdits && local.hasContent ->
                    destination.appendFollowUp(local).copy(dirty = true)
                else -> destination
            }
        // A rejected handoff must not advance the baseline or acknowledge a pending PATCH.
        loaded(document)
        if (!sameBase) submission = null
        return updated
    }

    fun restore(
        original: EditableComposerDraft,
        current: EditableComposerDraft,
    ): EditableComposerDraft {
        submission = null
        return original
            .appendFollowUp(current)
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
        if (!accepted) return remaining
        lastAcceptedEventId = eventId
        return remaining.copy(resetAfterSend = true)
    }

    sealed interface Write {
        data class Patch(val draft: EditableComposerDraft, val lastAcceptedEventId: String?) : Write

        data object Save : Write

        data object Reset : Write
    }

    fun write(draft: EditableComposerDraft, sending: Boolean): Write? {
        if (!draft.needsSave) return null
        if (draft.resetAfterSend && draft.sync != null) return Write.Reset
        if (sending) return null
        return when (protocol(draft)) {
            Protocol.Unread -> null
            Protocol.Patch -> Write.Patch(draft, lastAcceptedEventId)
            Protocol.Signed -> Write.Save
        }
    }

    // PATCH replaces the whole draft, including the previous send's clear. Only a
    // message accepted after this PATCH started can require another clear.
    private fun EditableComposerDraft.acknowledged(write: Write.Patch) =
        copy(
            dirty = dirty && revision != write.draft.revision,
            resetAfterSend = resetAfterSend && write.lastAcceptedEventId != lastAcceptedEventId,
        )

    // A save can finish during a send or after a subsequent edit. Its snapshot advances the
    // base of the current draft, but only the work acknowledged by this receipt is complete.
    fun saved(
        current: EditableComposerDraft,
        sent: EditableComposerDraft,
        write: Write,
        receipt: DraftReceipt?,
    ): EditableComposerDraft {
        if (write is Write.Patch) {
            loaded(write.draft.draftDocument())
            return current.acknowledged(write)
        }
        val confirmed = checkNotNull(receipt)
        val base = checkNotNull(sent.sync)
        val snapshot = Json.encodeToJsonElement(confirmed.sync).jsonObject
        // An autosave already in flight at submission can advance the clear by one revision.
        // Identical concurrent edits merge with refresh=false but still consume a revision.
        val savingSubmission =
            current.resetAfterSend || submission?.let { sent.revision <= it.localRevision } == true
        val superseded =
            when {
                write == Write.Reset || snapshot["epoch"] != base["epoch"] -> confirmed.refresh
                isThread && savingSubmission ->
                    confirmed.sync.revision > base.getValue("revision").jsonPrimitive.long + 1
                else -> false
            }
        if (superseded) submission = null
        val edited = current.revision != sent.revision
        return current.copy(
            sync = snapshot.takeUnless { superseded },
            resetAfterSend = current.resetAfterSend && !sent.resetAfterSend && !superseded,
            dirty = current.dirty && (edited || (sent.resetAfterSend && current.hasContent)),
        )
    }
}
