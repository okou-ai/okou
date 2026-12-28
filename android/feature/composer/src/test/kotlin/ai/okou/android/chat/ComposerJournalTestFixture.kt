@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.ChatComposerModel as ComposerModel
import androidx.test.core.app.ApplicationProvider
import java.io.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*

internal abstract class ComposerJournalTestFixture : AppFilesFixture() {
    protected val target = ComposerTarget(threadId = CHAT_PERSONAL)
    protected val conditionalPath = "/api/chat-threads/$CHAT_PERSONAL/composer-draft"

    protected class Fixture(
        root: File,
        dispatcher: TestDispatcher,
        val api: ComposerApiResponses,
        val client: ChatComposerService,
    ) :
        ComposerJournalSession(
            ApplicationProvider.getApplicationContext(),
            root,
            dispatcher,
            DefaultComposerFixtureIdentity,
            client,
        ) {
        val releaseSend = CountDownLatch(1)

        suspend fun serverText(threadId: String? = CHAT_PERSONAL) =
            client.composerDraft(ServerDraftTarget(threadId)).plainText()

        fun posts() = api.requests.count { it.method == "POST" }
    }

    protected fun checkLocal(action: suspend TestScope.(ComposerJournalSession) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withTestMain(dispatcher) {
            val session =
                ComposerJournalSession(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                    DefaultComposerFixtureIdentity,
                    service = null,
                )
            try {
                action(session)
            } finally {
                session.close()
            }
        }
    }

    protected fun check(action: suspend TestScope.(Fixture) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withTestMain(dispatcher) {
            val api = ComposerApiResponses(MockApiCommands())
            val routes =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) =
                        checkNotNull(api.commands.commandResponse(request)) {
                            "Unexpected composer request: $request"
                        }
                }
            withMockApiTransport(dispatcher = routes) { _, transport ->
                SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                    val client =
                        CanonicalChatComposerService(
                            ApiClient(transport),
                            transfers,
                            allowLoopbackCleartext = true,
                            onUploaded = { _, _ -> error("Unexpected upload") },
                        )
                    val fixture = Fixture(temporary.newFolder(), dispatcher, api, client)
                    try {
                        action(fixture)
                    } finally {
                        fixture.releaseSend.countDown()
                        fixture.close()
                    }
                }
            }
        }
    }

    protected suspend fun Fixture.openSynced() = open().also { it.awaitSync() }

    protected suspend fun ComposerModel.awaitPersistence(
        p: ComposerPersistence = ComposerPersistence.Durable,
    ) = uiState.first { it.persistence == p }

    protected suspend fun ComposerModel.awaitLoaded() = uiState.first { it.journal != null }

    protected suspend fun ComposerModel.awaitSync(
        sync: ComposerSync = ComposerSync.Saved,
        durable: Boolean = false,
        vararg dests: ComposerTarget = arrayOf(target),
    ) = uiState.first { s ->
        dests.all { s.sync(it) == sync } &&
            (!durable || s.persistence == ComposerPersistence.Durable)
    }

    protected suspend fun ComposerModel.editDurable(text: String, dest: ComposerTarget = target) {
        edit(dest, text)
        awaitPersistence()
    }

    protected fun ComposerModel.entry(dest: ComposerTarget = target) = uiState.value.entry(dest)

    protected suspend fun Fixture.holdSend(model: ComposerModel) {
        val posting = CompletableDeferred<Unit>()
        api.beforeSendReturn = {
            posting.complete(Unit)
            check(releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.send(target)
        posting.await()
    }

    protected fun syncSnapshot(revision: Int, epoch: Int = 1): JsonElement {
        val signature =
            epoch.toString(16).padStart(32, '0') + revision.toString(16).padStart(32, '0')
        return Json.parseToJsonElement(
            """{"epoch":$epoch,"revision":$revision,"ydoc":"AAA=","signature":"$signature"}""",
        )
    }

    protected fun Fixture.acceptSyncedDrafts(
        path: String,
        receipt: (JsonObject) -> JsonElement = { it.getValue("sync") },
    ) {
        val paths = if (path.endsWith("/draft")) listOf(path, conditionalPath) else listOf(path)
        for (put in paths) {
            api.commands.interceptCommandPath(put, "PUT") { request ->
                api.requests += request
                """{"sync":${receipt(request.jsonBody())},"refresh":false}""".toJsonResponse()
            }
        }
    }
}

internal abstract class ComposerDraftRetryFixture : ComposerJournalTestFixture() {
    protected val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    protected fun Fixture.persistNextSave(saved: JsonElement) {
        acceptSyncedDrafts(path) { body ->
            api.drafts[path] = JsonObject(body - "sent" + ("sync" to saved))
            saved
        }
    }

    protected suspend fun Fixture.acceptRetry(
        model: ComposerModel,
        eventId: String,
    ): ComposerState {
        api.rejectSend = false
        model.retryRejectedSend(CHAT_PERSONAL, eventId)
        return model.uiState.first {
            it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                it.draft(target)?.needsSave == false
        }
    }

    protected fun assertSignedDraftReset(f: Fixture) {
        val request = f.api.requests.single { it.method == "PUT" }
        assertEquals(conditionalPath, request.requestUrl?.encodedPath)
        val reset = request.jsonBody()
        assertEquals(syncSnapshot(4), reset["sync"])
        assertEquals(JsonPrimitive("ifUnchanged"), reset["sent"])
        assertEquals(JsonNull, reset["draftUserMessage"])
        assertEquals(JsonNull, reset["draftAttachments"])
    }

    protected suspend fun rejectOriginal(
        f: Fixture,
        text: String = "Original",
    ): Pair<ComposerModel, String> {
        f.api.drafts[path] = JsonObject(plainDraftDocument(text) + ("sync" to syncSnapshot(4)))
        f.acceptSyncedDrafts(path)
        f.api.rejectSend = true
        val model = f.openSynced()
        model.send(target)
        val rejected =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Rejected &&
                    target.key !in it.busy
            }
        val eventId = checkNotNull(rejected.entry(target).receipt).eventId
        assertFalse(checkNotNull(rejected.draft(target)).needsSave)
        return model to eventId
    }

    protected fun Fixture.replaceBeforeRetry(text: String, epoch: Int = 1) {
        // The other device has committed. No change notification has reached this editor.
        val newer = syncSnapshot(5, epoch)
        api.drafts[path] = JsonObject(plainDraftDocument(text) + ("sync" to newer))
        api.commands.interceptCommandPath(conditionalPath, "PUT") { request ->
            api.requests += request
            """{"sync":$newer,"refresh":true}""".toJsonResponse()
        }
    }
}
