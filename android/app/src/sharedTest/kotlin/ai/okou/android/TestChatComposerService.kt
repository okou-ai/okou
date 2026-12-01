package ai.okou.android

import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.plainDraftDocument

/** Existing shell/auth fixtures do not expose a remote text-write capability. */
class TestChatComposerService : ChatComposerService {
    override suspend fun newChatReady(): Boolean = false

    override suspend fun composerDraft(target: ServerDraftTarget): ComposerDraft =
        plainDraftDocument("")

    override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
        error("No draft backend in this fixture")

    override suspend fun createThread(
        request: CreateThreadRequest,
    ): ai.okou.android.api.generated.CreatedThread = error("No command backend in this fixture")

    override suspend fun sendInput(
        request: SendRequestVariant1,
    ): ai.okou.android.api.generated.AcceptedInput = error("No command backend in this fixture")

    override suspend fun sendFirstInput(
        request: SendRequestVariant4,
    ): ai.okou.android.api.generated.AcceptedInput = error("No command backend in this fixture")

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation =
        error("No command backend in this fixture")
}
