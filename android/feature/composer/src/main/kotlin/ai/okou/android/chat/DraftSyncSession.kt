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
    private data class Submission(
        val eventId: String,
        val localRevision: Long,
        val threadSnapshot: JsonObject?,
    )

    private var submission: Submission? = null
    private var patchBase: ComposerDraft? = null
    private var unconfirmedWrite: Write.Replacement? = null
    private val uncertainReplacements = mutableMapOf<Long, EditableComposerDraft>()
    private var lastAcceptedEventId: String? = null
    var readable = false

    private fun loaded(document: ComposerDraft) {
        pendingWrite(null)
        patchBase = document.takeUnless { it["sync"] is JsonObject }
    }

    fun pendingWrite(write: Write.Replacement?) {
        unconfirmedWrite = write
        readable = write == null
    }

    // The journal stores a version to clear, replace conditionally or edit.
    // A quick reply cannot claim the version still awaiting an earlier clear.
    private val EditableComposerDraft.editBase: JsonObject?
        get() = sync.takeUnless { isThread && resetAfterSend }

    fun submit(draft: EditableComposerDraft, eventId: String): EditableComposerDraft {
        uncertainReplacements.clear()
        // Only a restored signed snapshot or a successful read can identify a saved draft.
        val base = draft.editBase
        submission =
            if (base == null && patchBase == null) null
            else Submission(eventId, draft.revision, base.takeIf { isThread })
        return draft.cleared(isThread)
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

    // Include bindings and uploads, normalizing computer mentions projected as text by the read
    // API.
    private fun ComposerDraft.matches(document: ComposerDraft) =
        this["draftAttachments"] == document["draftAttachments"] &&
            messageParts() == document.messageParts()

    private fun EditableComposerDraft.confirmedReplacement(
        document: ComposerDraft,
        snapshot: JsonObject?,
    ): EditableComposerDraft? {
        if (!replaceIfUnchanged || snapshot == null) return null
        // A read can overtake a PUT whose receipt was lost. Until the version changes,
        // any of those attempts could still win, even if a newer retry loses.
        (unconfirmedWrite as? Write.ReplaceIfUnchanged)?.draft?.let {
            uncertainReplacements[it.revision] = it
        }
        if (!snapshot.follows(checkNotNull(sync))) return null
        // After restart only the durable draft is available.
        return uncertainReplacements.values
            .ifEmpty { listOf(this) }
            .lastOrNull {
                it.attachments.all { file -> file.reference != null } &&
                    it.draftDocument().matches(document)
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
        val confirmed =
            (unconfirmedWrite as? Write.Patch)?.takeIf {
                snapshot == null && it.draft.draftDocument().matches(document)
            }
        val replacement = current.confirmedReplacement(document, snapshot)
        val local =
            when {
                confirmed != null -> current.acknowledged(confirmed)
                replacement != null ->
                    current.copy(
                        sync = snapshot,
                        dirty = current.revision != replacement.revision,
                        replaceIfUnchanged = false,
                    )
                else -> current
            }
        val sameBase =
            if (snapshot != null) (local.sync ?: submission?.threadSnapshot) == snapshot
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
            isThread && snapshot != null && (local.editBase == null || local.replaceIfUnchanged)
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
                useRemote -> local.copy(resetAfterSend = false).refreshed(remote, snapshot)
                else ->
                    local.copy(
                        sync = document.syncForEdit(local),
                        resetAfterSend = false,
                        replaceIfUnchanged = independentInput && sameBase,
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
        if (!updated.replaceIfUnchanged) uncertainReplacements.clear()
        if (!sameBase || (!keepSubmitted && local.dirty)) submission = null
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
            resetAfterSend = true,
        )
    }

    private fun JsonObject.follows(base: JsonObject) =
        this["epoch"] == base["epoch"] &&
            getValue("revision").jsonPrimitive.long ==
                base.getValue("revision").jsonPrimitive.long + 1

    sealed interface Step

    data object Read : Step

    sealed interface Write : Step {
        sealed interface Replacement : Write {
            val draft: EditableComposerDraft
        }

        data class Patch(
            override val draft: EditableComposerDraft,
            val lastAcceptedEventId: String?,
        ) : Replacement

        data class ReplaceIfUnchanged(override val draft: EditableComposerDraft) : Replacement

        data object Save : Write

        data object Reset : Write
    }

    fun next(draft: EditableComposerDraft, sending: Boolean): Step? =
        when {
            !draft.needsSave -> null
            draft.resetAfterSend && draft.sync != null -> Write.Reset
            sending -> null
            draft.replaceIfUnchanged -> Write.ReplaceIfUnchanged(draft)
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
        if (write is Write.ReplaceIfUnchanged) {
            pendingWrite(null)
            if (!confirmed.refresh) uncertainReplacements.clear()
        }
        val base = checkNotNull(sent.sync)
        val snapshot = Json.encodeToJsonElement(confirmed.sync).jsonObject
        // An autosave already in flight at submission can advance the clear by one revision.
        // Identical concurrent edits merge with refresh=false but still consume a revision.
        val savingSubmission = isThread && current.editBase == null
        val superseded =
            when {
                write == Write.Reset ||
                    write is Write.ReplaceIfUnchanged ||
                    snapshot["epoch"] != base["epoch"] -> confirmed.refresh
                savingSubmission ->
                    confirmed.sync.revision > base.getValue("revision").jsonPrimitive.long + 1
                else -> false
            }
        if (superseded) {
            submission = null
            readable = false
            // The rejected attempt committed nothing. A previous one might still own
            // the winning version, so retain its base for the next read.
            if (current.replaceIfUnchanged) {
                if (uncertainReplacements.isNotEmpty()) return current
                return current.copy(sync = null, replaceIfUnchanged = false)
            }
        } else if (isThread && current.sync == null) {
            // This save started before Send. Its receipt belongs to the frozen submission.
            submission = submission?.copy(threadSnapshot = snapshot)
            return current
        }
        val edited = current.revision != sent.revision
        return current.copy(
            sync = snapshot.takeUnless { superseded },
            replaceIfUnchanged = false,
            resetAfterSend = current.resetAfterSend && !sent.resetAfterSend && !superseded,
            dirty = current.dirty && (edited || (sent.resetAfterSend && current.hasContent)),
        )
    }
}
