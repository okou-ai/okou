package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import kotlinx.serialization.json.JsonObject

/** One per server draft, shared by Home and Project. Only the journal survives process death. */
internal class DraftSyncSession {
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

    // PATCH has no version. Include bindings and uploads, normalizing computer mentions
    // projected as text by the read API.
    private fun ComposerDraft.matches(document: ComposerDraft) =
        this["draftAttachments"] == document["draftAttachments"] &&
            messageParts() == document.messageParts()

    fun read(
        current: EditableComposerDraft,
        document: ComposerDraft,
        pending: PendingText?,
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
        // Keep a different workspace message out of the first input's follow-up editor.
        // A choice may come before or after this read. Reconcile at settlement in both cases.
        if (
            !sameBase &&
                pending?.firstInput != null &&
                local.pendingBodyRevision == null &&
                remote.hasContent
        ) {
            readable = false
            return local.copy(resetAfterSend = false)
        }
        val submitted =
            sameBase &&
                (local.resetAfterSend || pending != null && submission?.eventId == pending.eventId)
        // The plain editor may have independent edits while a forwarded draft is paused.
        // Only an explicit handoff can combine the two, and only for an unseen document.
        val separateEdits =
            local.dirty &&
                !sameBase &&
                local.structuredParts == null &&
                remote.structuredParts != null
        val useRemote = !submitted && (!local.dirty || separateEdits)
        val destination =
            if (useRemote) local.copy(resetAfterSend = false).refreshed(remote, snapshot)
            else if (
                !sameBase &&
                    local.restoredBodyRevision != null &&
                    local.pendingBodyRevision == local.restoredBodyRevision
            )
                local.recoverWorkspaceDraft(remote, snapshot)
            else if (!sameBase && local.dirty && local.pendingBodyRevision == null) {
                // A replacement draft never belongs to the old send or its pending reset.
                local
                    .copy(resetAfterSend = false)
                    .refreshed(remote.copy(visualization = local.visualization), snapshot)
            } else
                local.copy(
                    sync = document.syncForEdit(local),
                    resetAfterSend = sameBase && local.resetAfterSend,
                )
        val updated =
            if (suggestion == null) destination
            else
                destination.prependSuggestion(
                    suggestion,
                    if (useRemote) document.messageParts() else null,
                    local.takeIf { separateEdits },
                ) ?: return null
        // A rejected handoff must not advance the baseline or acknowledge a pending PATCH.
        loaded(document)
        if (!sameBase) submission = null
        return if (updated.restoredBodyRevision == null) updated
        else updated.copy(restoredBodyRevision = null)
    }

    // A copy of the submitted body may already be saved, with different files or preferences.
    // Reuse the local attachment keys so the rejection merge keeps each occurrence once.
    private fun EditableComposerDraft.recoverWorkspaceDraft(
        remote: EditableDraftContent,
        snapshot: JsonObject?,
    ): EditableComposerDraft {
        val incoming = EditableComposerDraft(attachments = attachments).refreshed(remote, snapshot)
        val sameBody =
            copy(visualization = remote.visualization).messageParts(emptyList()) ==
                incoming.messageParts(emptyList())
        val addition =
            if (sameBody) EditableComposerDraft(attachments = incoming.attachments) else incoming
        return mergeRejectedWith(addition)
            .copy(
                sync = snapshot,
                resetAfterSend = false,
                visualization =
                    if (visualizationEdit == null && visualization == null) remote.visualization
                    else visualization,
            )
    }

    fun restore(
        original: EditableComposerDraft,
        current: EditableComposerDraft,
    ): EditableComposerDraft {
        submission = null
        val revision = current.revision + 1
        // An explicit clear in the follow-up also supersedes the rejected selection.
        val edited = current.visualizationEdit != null || current.visualization != null
        return original
            .mergeRejectedWith(current)
            .copy(
                dirty = true,
                revision = revision,
                sync = current.sync,
                resetAfterSend = current.resetAfterSend,
                visualization = if (edited) current.visualization else original.visualization,
                visualizationEdit = current.visualizationEdit ?: original.visualizationEdit,
                restoredBodyRevision =
                    revision.takeIf { !readable && current.pendingBodyRevision == null },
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
            visualizationEdit = visualizationEdit?.savedThrough(write.draft.revision),
        )

    // A save can finish during a send or after a subsequent edit. Its snapshot advances the
    // base of the current draft, but only the work acknowledged by this receipt is complete.
    fun saved(
        current: EditableComposerDraft,
        sent: EditableComposerDraft,
        write: Write,
        snapshot: JsonObject?,
        refresh: Boolean,
    ): EditableComposerDraft {
        if (write is Write.Patch) {
            loaded(write.draft.draftDocument())
            return current.acknowledged(write)
        }
        checkNotNull(snapshot)
        // A refresh in a different epoch reports a replacement we have never read.
        // Installing its snapshot now would let the next edit bypass hydration.
        val replaced = refresh && snapshot["epoch"] != sent.sync?.get("epoch")
        val edited = current.revision != sent.revision
        return current.copy(
            sync = snapshot.takeUnless { replaced },
            resetAfterSend = current.resetAfterSend && !sent.resetAfterSend,
            dirty =
                current.dirty &&
                    (edited || sent.resetAfterSend && (current.hasContent || replaced)),
            visualizationEdit =
                if (sent.resetAfterSend || replaced) current.visualizationEdit
                else current.visualizationEdit?.savedThrough(sent.revision),
        )
    }
}
