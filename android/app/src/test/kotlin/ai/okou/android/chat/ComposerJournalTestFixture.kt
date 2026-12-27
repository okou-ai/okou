@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.*
import ai.okou.android.chat.ChatComposerModel as ComposerModel
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*

internal abstract class ComposerJournalTestFixture : AppFilesFixture() {
    protected val target = ComposerTarget(threadId = CHAT_PERSONAL)
    protected val conditionalPath = "/api/chat-threads/$CHAT_PERSONAL/composer-draft"

    protected class Fixture(val root: File, private val dispatcher: TestDispatcher) {
        val api = ComposerApiFixture()
        val releaseSend = CountDownLatch(1)
        private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var store = ComposerJournalStore(context, root, dispatcher)
            private set

        private val owners = mutableMapOf<ViewModelStore, Job>()

        fun model(
            identity: WorkspaceIdentity = api.identity,
            service: ChatComposerService? = api.service,
        ): ComposerModel {
            val owner = ViewModelStore()
            val vm = owner.testModel { ComposerModel(service, store, identity, { true }, {}, {}) }
            owners[owner] = vm.viewModelScope.coroutineContext.job
            return vm
        }

        fun open(
            dest: ComposerTarget = ComposerTarget(threadId = CHAT_PERSONAL),
            identity: WorkspaceIdentity = api.identity,
            service: ChatComposerService? = api.service,
        ) = model(identity, service).also { it.open(dest) }

        private suspend fun clearModels() {
            try {
                runAllCleanups(owners.keys.map { it::clear })
            } finally {
                // Run detached editors without advancing the debounce clock on a local restart.
                dispatcher.scheduler.runCurrent()
                if (owners.values.any { !it.isCompleted }) cancelAndJoinFixtureJobs(owners.values)
                owners.clear()
            }
        }

        private suspend fun closeJournal() =
            withContext(NonCancellable) {
                try {
                    clearModels()
                } finally {
                    withTimeout(5_000) { store.close() }
                }
            }

        suspend fun reopen() {
            closeJournal()
            store = ComposerJournalStore(context, root, dispatcher)
        }

        suspend fun close() {
            releaseSend.countDown()
            try {
                closeJournal()
            } finally {
                api.close()
            }
        }

        fun journalFile() = root.resolve("${api.identity.workspaceStorageKey()}.json")

        fun file() = checkNotNull(root.listFiles()).single { it.extension == "json" }

        suspend fun journal() = store.load(api.identity).journal

        suspend fun serverText(threadId: String? = CHAT_PERSONAL) =
            api.service.composerDraft(ServerDraftTarget(threadId)).plainText()

        fun posts() = api.requests.count { it.method == "POST" }
    }

    protected fun check(action: suspend TestScope.(Fixture) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withTestMain(dispatcher) {
            val fixture = Fixture(temporary.newFolder(), dispatcher)
            try {
                action(fixture)
            } finally {
                fixture.close()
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
            api.chats.interceptCommandPath(put, "PUT") { request ->
                api.requests += request
                """{"sync":${receipt(request.jsonBody())},"refresh":false}""".toJsonResponse()
            }
        }
    }
}

internal abstract class ComposerDraftRetryFixture : ComposerJournalTestFixture() {
    protected val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    protected fun JsonObject.savedReplacement(saved: JsonElement): JsonObject {
        val receipt = JsonObject(getValue("replacement").jsonObject + ("sync" to saved))
        return JsonObject(this - "sent" + ("sync" to saved) + ("replacement" to receipt))
    }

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
        api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            api.requests += request
            """{"sync":$newer,"refresh":true}""".toJsonResponse()
        }
    }
}
