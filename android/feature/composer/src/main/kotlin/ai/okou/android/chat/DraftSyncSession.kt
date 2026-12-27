package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.ConditionalThreadDraftReplacement
import ai.okou.android.api.generated.DraftReceipt
import ai.okou.android.api.generated.DraftReplacementReceipt
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** One per server draft, shared by Home and Project. Only the journal survives process death. */
class DraftSyncSession(private val isThread: Boolean = false) {
    private data class Submission(
        val eventId: String,
        val localRevision: Long,
        val threadSnapshot: JsonObject?,
        val replacementId: String?,
    )

    private var submission: Submission? = null
    private var patchBase: ComposerDraft? = null
    private var unconfirmedPatch: Write.Patch? = null
    private var lastAcceptedEventId: String? = null
    var readable = false

    private fun loaded(document: ComposerDraft) {
        pendingWrite(null)
        patchBase = document.takeUnless { it["sync"] is JsonObject }
    }

    fun pendingWrite(write: Write.Replacement?) {
        unconfirmedPatch = write as? Write.Patch
        readable = write == null
    }

    // The journal stores a version to clear, replace conditionally or edit.
    // A quick reply cannot claim the version still awaiting an earlier clear.
    private val EditableComposerDraft.editBase: JsonObject?
        get() = sync.takeUnless { isThread && resetAfterSend }

    fun submit(draft: EditableComposerDraft, eventId: String): EditableComposerDraft {
        // Only a restored signed snapshot or a successful read can identify a saved draft.
        val base = draft.editBase
        submission =
            if (base == null && patchBase == null) null
            else Submission(eventId, draft.revision, base.takeIf { isThread }, draft.replacementId)
        return draft.cleared(isThread)
    }

    private fun advanceSubmission(snapshot: JsonObject) {
        submission = submission?.copy(threadSnapshot = snapshot, replacementId = null)
    }

    fun retry(draft: EditableComposerDraft, eventId: String): EditableComposerDraft {
        val original = submission ?: return draft
        if (original.eventId != eventId) return draft
        // Until the follow-up reads a base, retry still owns the submitted version only.
        if (original.threadSnapshot != null && draft.editBase == null) return draft
        if (original.localRevision == draft.revision) return draft.cleared(isThread)
        submission = null
        return draft
    }

    fun isSubmitting(eventId: String) = submission?.eventId == eventId

    // Unsigned PATCH has no receipt identity. Compare bindings and uploads as well as text.
    private fun ComposerDraft.matches(document: ComposerDraft) =
        this["draftAttachments"] == document["draftAttachments"] &&
            messageParts() == document.messageParts()

    internal fun pendingReplacementId(draft: EditableComposerDraft?) =
        draft?.replacementId ?: submission?.replacementId

    private fun ComposerDraft.replacementReceipt(
        id: String?,
        base: JsonObject?,
    ): DraftReplacementReceipt? {
        if (id == null || base == null) return null
        val marker = this["replacement"] ?: return null
        val saved = Json.decodeFromJsonElement<DraftReplacementReceipt>(marker)
        if (saved.id != id) return null
        val sync = saved.sync ?: return saved
        return saved.takeIf {
            sync.epoch == base.getValue("epoch").jsonPrimitive.long &&
                sync.revision == base.getValue("revision").jsonPrimitive.long + 1
        }
    }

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
        // If Send freed the editor, the write belongs to the submission until acceptance
        // transfers its version to the journal for a conditional clear.
        val base = current.sync ?: submission?.threadSnapshot
        // Confirm the original save first. Later edits use its signed branch, even if
        // the latest draft has since changed or been erased on another device.
        val saved = document.replacementReceipt(pendingReplacementId(current), base)
        // Delivery confirms the edit without leaving a merge base or a version to clear.
        val confirmedBase =
            if (saved == null) base else saved.sync?.let { Json.encodeToJsonElement(it).jsonObject }
        val local =
            when {
                confirmed != null -> current.acknowledged(confirmed)
                saved != null && current.replacementId != null ->
                    current.copy(
                        sync = confirmedBase,
                        dirty = current.dirty && current.revision != saved.revision,
                        replacementId = null,
                    )
                else -> current
            }
        // A receipt for an earlier version never authorizes clearing a later one.
        val sameBase =
            if (snapshot != null) confirmedBase == snapshot
            else confirmed != null || patchBase?.matches(document) == true
        // Sending frees the editor. Even after rejection, a refresh of the same baseline
        // can read the handoff we already loaded, without adopting unrelated hidden parts.
        val remote =
            if (suggestion != null || local.structuredParts != null || sameBase)
                document.structuredContent()
            else document.editableContent()
        if (remote == null) return null
        // Reading the submitted version while delivery is pending must not attach it to
        // the next editor. After rejection a fresh read can reopen that version instead.
        val keepSubmitted =
            sameBase &&
                (local.resetAfterSend || pendingEventId != null && isSubmitting(pendingEventId))
        val independentInput =
            isThread && snapshot != null && (local.editBase == null || local.replacementId != null)
        // A forwarded document still requires an explicit handoff before it can be combined.
        val separateEdits =
            local.dirty &&
                !sameBase &&
                (independentInput ||
                    local.structuredParts == null && remote.structuredParts != null)
        val useRemote = separateEdits || (!local.dirty && !keepSubmitted)
        val destination =
            when {
                keepSubmitted -> local
                separateEdits ->
                    EditableComposerDraft(revision = local.revision).refreshed(remote, snapshot)
                useRemote ->
                    local
                        .copy(resetAfterSend = false, replacementId = null)
                        .refreshed(remote, snapshot)
                else ->
                    local.copy(
                        sync = document.syncForEdit(local),
                        resetAfterSend = false,
                        replacementId =
                            if (independentInput && sameBase)
                                local.replacementId ?: UUID.randomUUID().toString()
                            else null,
                    )
            }
        val updated =
            when {
                // Native quote editors cannot carry hidden parts from a pending handoff.
                suggestion != null || separateEdits && local.structuredParts != null ->
                    destination.combineHandoff(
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
        if (!sameBase || (!keepSubmitted && local.dirty)) submission = null
        else if (saved != null) advanceSubmission(checkNotNull(snapshot))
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
        // After rejection a reread can still identify the original. Retry checks local edits.
        if (!accepted) return remaining
        submission = null
        lastAcceptedEventId = eventId
        return remaining.copy(
            sync = original.threadSnapshot ?: remaining.sync,
            replacementId = original.replacementId,
            resetAfterSend = true,
        )
    }

    sealed interface Step

    data object Read : Step

    sealed interface Write : Step {
        sealed interface Replacement : Write

        data class Patch(
            val draft: EditableComposerDraft,
            val lastAcceptedEventId: String?,
        ) : Replacement

        data class ReplaceIfUnchanged(val replacement: ConditionalThreadDraftReplacement) :
            Replacement

        data object Save : Write

        data object Reset : Write
    }

    fun next(draft: EditableComposerDraft, sending: Boolean): Step? =
        when {
            !draft.needsSave -> null
            draft.resetAfterSend && draft.sync != null -> Write.Reset
            sending -> null
            draft.replacementId != null ->
                Write.ReplaceIfUnchanged(
                    ConditionalThreadDraftReplacement(draft.replacementId, draft.revision),
                )
            draft.editBase != null -> Write.Save
            patchBase != null -> Write.Patch(draft, lastAcceptedEventId)
            // A follow-up after rejection needs its own baseline before autosave.
            else -> Read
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
        if (write is Write.ReplaceIfUnchanged) pendingWrite(null)
        val base = checkNotNull(sent.sync)
        val snapshot = Json.encodeToJsonElement(confirmed.sync).jsonObject
        // An autosave already in flight at submission can advance the clear by one revision.
        // Identical concurrent edits merge with refresh=false but still consume a revision.
        val savingSubmission = isThread && current.editBase == null
        val edited = current.revision != sent.revision
        val reread =
            when {
                // Another device may have sent the replacement before its response arrived.
                // Resolve the pending ID before attaching newer input to that epoch.
                write is Write.ReplaceIfUnchanged ->
                    confirmed.refresh || (edited && !savingSubmission)
                write == Write.Reset || snapshot["epoch"] != base["epoch"] -> confirmed.refresh
                savingSubmission ->
                    confirmed.sync.revision > base.getValue("revision").jsonPrimitive.long + 1
                else -> false
            }
        if (reread) {
            readable = false
            // A retry or clear may have lost to our own replacement. Check the winner first.
            if (current.replacementId != null || submission?.replacementId != null) return current
            submission = null
        } else if (isThread && current.sync == null) {
            // This save started before Send. Its receipt belongs to the frozen submission.
            advanceSubmission(snapshot)
            return current
        }
        return current.copy(
            sync = snapshot.takeUnless { reread },
            replacementId = null,
            resetAfterSend = current.resetAfterSend && !sent.resetAfterSend && !reread,
            dirty = current.dirty && (edited || (sent.resetAfterSend && current.hasContent)),
        )
    }
}
