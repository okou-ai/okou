package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.ArtifactApiFixture as ArtifactApi
import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.artifacts.ArtifactCatalogModel as CatalogModel
import ai.okou.android.artifacts.ArtifactProblem as Problem
import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.state.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

private val DEFAULT_OVERLAY_MARKDOWN =
    "~~~kotlin\n${(1..16).joinToString("\n") { "val item$it = $it" }}\n~~~"

private fun documentVisit(id: String, threadId: String? = null): ArtifactPreviewVisit =
    ArtifactPreviewVisit(
        threadId,
        listOf(ArtifactPreviewEntry(id, id, item = ArtifactItem(id, id, ArtifactKind.File, null))),
        0,
    )

private fun CatalogModel.preview(id: String) = observePreview(id).value

private fun CatalogModel.hasText(id: String): Boolean = preview(id)?.content is ArtifactContent.Text

private fun CatalogModel.markdown(id: String) =
    (preview(id)?.content as? ArtifactContent.Text)?.markdown

private val CatalogModel.overlay
    get() = previewStore.documentOverlay
private val CatalogModel.docReturn
    get() = previewStore.documentReturn

private fun CatalogModel.closeOverlay(target: ArtifactDocumentOverlay? = null) {
    if (target != null) previewStore.closeDocumentOverlay(target)
    else previewStore.closeDocumentOverlay()
}

private fun CatalogModel.openChecklistVisit(
    fixture: ArtifactApi,
    visit: ArtifactPreviewVisit = documentVisit(fixture.checklist.id),
) = previewStore.openDocumentVisit(fixture.summary.id, "link:checklist", visit)

private fun createOverlayCatalogModel(
    store: ViewModelStore,
    api: ChatApi,
    key: String = "catalog",
    sessionFailure: (Exception) -> Unit = {},
): CatalogModel =
    store.own(key, CatalogModel(api.service.artifacts, sessionFailure = sessionFailure))

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ArtifactDocumentOverlayTest : ActivityFileFixture() {
    private fun withOverlayFixture(
        markdown: String? = null,
        selectSummary: Boolean = false,
        includeVideo: Boolean = false,
        sessionFailure: (Exception) -> Unit = {},
        configure: ChatApi.(ArtifactApi) -> Unit = {},
        block: ChatApi.(ArtifactApi, CatalogModel, ViewModelStore) -> Unit,
    ): Unit =
        ChatApi().use { api ->
            val fixture = ArtifactApi(api, includeVideo = includeVideo).apply { install() }
            if (markdown != null)
                api.interceptCommandPath("/artifact-bytes/summary") {
                    MockResponse().setBody(markdown)
                }
            api.configure(fixture)
            compose.withViewModelStore { store ->
                val model = compose.runOnUiThread {
                    createOverlayCatalogModel(store, api, sessionFailure = sessionFailure).apply {
                        if (selectSummary) {
                            setActive(true, showCatalog = false)
                            select(fixture.summary.id)
                        }
                    }
                }
                if (selectSummary)
                    waitMainIdle(5_000) { model.markdown(fixture.summary.id) != null }
                api.block(fixture, model, store)
            }
        }

    @Test
    fun fullCodeLayerRetiresToDocumentErrorWhenReplacementReadFailsTemporarily() =
        assertReplacementRetiresOverlay(
            body = DEFAULT_OVERLAY_MARKDOWN,
            open = { f, m -> openFullCode(m, f.summary.id) },
            assertGone = { tag("conversation_full_code").assertDoesNotExist() },
        )

    @Test
    fun linkedOverlayRetiresToDocumentErrorWhenReplacementReadFailsTemporarily() =
        assertReplacementRetiresOverlay(
            body = "[Checklist](/artifacts/checklist1.md)",
            open = { f, m ->
                setLinkPreview(m, f.summary.id)
                waitForText("Checklist")
                text("Checklist").performFirstLinkClick()
                waitForText("Check the release notes")
            },
            assertGone = { text("Check the release notes").assertDoesNotExist() },
        )

    @Test
    fun passivePageResolvesReadableFileAndRechecksReplacementOnResume() {
        val existing = temporary.newFile("ready.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val missing = File(temporary.root, "missing.png")
        val fileState = mutableStateOf<File?>(null)
        val interactive = mutableStateOf(false)
        val lifecycle = TestLifecycleOwner(Lifecycle.State.STARTED)
        var observed: LocalFileState? = LocalFileState.Unavailable
        setInteractiveContent(interactive = { interactive.value }, lifecycle = lifecycle) {
            observed = rememberReadableFileState(fileState.value)
        }
        compose.expectAfterIdle { assertNull(observed) }
        compose.runOnIdle { fileState.value = existing }
        waitIdle(5_000) { observed == LocalFileState.Ready(existing) }
        compose.runOnIdle {
            interactive.value = true
            lifecycle.currentState = Lifecycle.State.RESUMED
            fileState.value = missing
        }
        waitIdle(5_000) { observed == LocalFileState.Unavailable }
    }

    private fun setInteractiveContent(
        interactive: () -> Boolean = { true },
        lifecycle: TestLifecycleOwner? = null,
        content: @Composable () -> Unit,
    ) = compose.setOkouContent {
        val providers = buildList {
            add(LocalDestinationInteractive provides interactive())
            if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
        }
        CompositionLocalProvider(*providers.toTypedArray(), content = content)
    }

    private fun assertReplacementRetiresOverlay(
        body: String,
        open: (ArtifactApi, CatalogModel) -> Unit,
        assertGone: () -> Unit,
    ) {
        val fail = AtomicBoolean(false)
        withOverlayFixture(
            markdown = body,
            configure = { f ->
                val v2 = server.url("/artifact-bytes/summary-v2")
                val s = f.summary
                val json =
                    """{"id":"${s.id}","title":"${s.title}","kind":"file","createdAt":"${s.date}","updatedAt":"${s.date}","thumbnail":null,"sourceChatThreadId":"$CHAT_PERSONAL","file":{"id":"${s.id}","filename":"launch.md","contentType":"text/markdown","size":40,"url":"$v2","previewImageUrl":null}}"""
                interceptCommandPath("/api/artifacts/catalog/${s.id}") {
                    if (fail.get()) json.toJsonResponse() else null
                }
                interceptCommandPath("/artifact-bytes/summary-v2") {
                    httpStatusResponse(503, retryAfter = "0")
                }
            },
        ) { f, model, _ ->
            open(f, model)
            fail.set(true)
            compose.runOnIdle(model::pauseAndResume)
            val unavail = compose.activity.getString(MediaR.string.artifact_preview_unavailable)
            waitMainIdle { model.overlay == null && showsText(unavail) }
            assertNull(model.docReturn)
            assertGone()
            text(unavail).assertIsDisplayed()
        }
    }

    private fun setVisitContent(clipboard: Clipboard? = null, content: @Composable () -> Unit) =
        compose.setOkouContent {
            if (clipboard != null)
                CompositionLocalProvider(LocalClipboard provides clipboard, content = content)
            else content()
        }

    private fun setLinkPreview(model: CatalogModel, link: String, clipboard: Clipboard? = null) =
        setVisitContent(clipboard) {
            val actions = rememberArtifactPreviewActions()
            ChatArtifactLinkPreview(model, link, wide = false, onClose = {}, actions = actions)
        }

    private fun showsText(label: String) = hasAny(hasText(label))

    private fun openFullCode(model: CatalogModel, summaryId: String) {
        setLinkPreview(model, summaryId)
        waitForText("View full code")
        text("View full code").scrollAndClick()
        waitMainIdle(5_000) { hasAny(hasTestTag("conversation_full_code")) }
    }

    private fun waitForText(label: String) = waitMainIdle(5_000) { showsText(label) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ArtifactDocumentOverlayStoreTest : AppFilesFixture() {

    private suspend fun TestScope.awaitCondition(
        condition: () -> Boolean,
    ) {
        val timeoutMillis = 5_000L
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (true) {
            runCurrent()
            if (condition()) return
            assertTrue("Condition not met within ${timeoutMillis}ms", System.nanoTime() < deadline)
            withContext(Dispatchers.Default) { delay(10) }
        }
    }

    private fun CatalogModel.openAndSelectOverlay(
        openerId: String,
        targetId: String,
        openingFocus: String = "link:checklist",
        threadId: String? = null,
        overlay: Boolean = true,
        item: ArtifactItem? = null,
    ): ArtifactPreviewVisit {
        val visit =
            if (item != null) {
                val entries = listOf(ArtifactPreviewEntry(targetId, item.title, item = item))
                ArtifactPreviewVisit(threadId, entries, 0)
            } else {
                documentVisit(targetId, threadId = threadId)
            }
        assertTrue(previewStore.openDocumentVisit(openerId, openingFocus, visit))
        previewStore.selectForVisit(visit, targetId, item, threadId, overlay = overlay)
        return visit
    }

    private fun TestScope.resumeWithUnavailable(
        model: CatalogModel,
        unavailable: MutableStateFlow<Set<String>>,
        ids: Set<String> = emptySet(),
    ) {
        runStep { unavailable.value = ids }
        runStep { model.pauseAndResume() }
    }

    private fun TestScope.reactivateWithoutCatalog(model: CatalogModel) {
        model.setActive(false)
        runStep { model.setActive(true, showCatalog = false) }
    }

    private suspend fun TestScope.awaitMissingPreview(model: CatalogModel, id: String) {
        awaitCondition {
            val preview = model.preview(id)
            preview?.problem == Problem.Missing && preview.content == null
        }
    }

    private suspend fun TestScope.awaitSummaryRevisionChange(
        model: CatalogModel,
        fixture: ArtifactApi,
        previousRevision: ByteString,
        extra: () -> Boolean = { true },
    ) = awaitCondition {
        val next = model.markdown(fixture.summary.id)?.revision
        next != null &&
            next != previousRevision &&
            model.preview(fixture.checklist.id) == null &&
            extra()
    }

    private suspend fun TestScope.startProjectChecklist(model: CatalogModel, fixture: ArtifactApi) =
        openChecklistOverlay(model, fixture, CHAT_IN_PROJECT, overlay = false, awaitLoaded = false)

    private suspend fun TestScope.openChecklistOverlay(
        model: CatalogModel,
        fixture: ArtifactApi,
        threadId: String? = null,
        overlay: Boolean = true,
        awaitLoaded: Boolean = true,
    ) {
        val _ =
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.checklist.id,
                threadId = threadId,
                overlay = overlay,
            )
        if (awaitLoaded) awaitCondition { model.markdown(fixture.checklist.id) != null }
    }

    private fun withLoadedSummary(
        markdown: String? = DEFAULT_OVERLAY_MARKDOWN,
        unavailable: MutableStateFlow<Set<String>>? = null,
        sourceChatId: String? = null,
        query: ArtifactQuery? = null,
        selectId: (ArtifactApi) -> String = { it.summary.id },
        configure: (ChatApi, ArtifactApi) -> Unit = { _, _ -> },
        block: suspend TestScope.(ChatApi, CatalogModel, ArtifactApi) -> Unit,
    ) =
        withArtifactCatalogFixture(
            unavailableThreads = unavailable ?: emptyFlow(),
            query = query,
            onSessionFailure = {},
            configure = { api, fixture ->
                if (markdown != null)
                    api.interceptCommandPath("/artifact-bytes/summary") {
                        MockResponse().setBody(markdown)
                    }
                configure(api, fixture)
            },
        ) { api, fixture, model ->
            val targetId = selectId(fixture)
            if (sourceChatId != null) model.select(targetId, sourceChatId = sourceChatId)
            else model.select(targetId)
            awaitCondition { model.markdown(targetId) != null }
            block(api, model, fixture)
        }

    @Test
    fun unavailableChatClearsOverlayAndReturnAndFailsClosedInsideOverlayModel() {
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withLoadedSummary(unavailable = unavailable, sourceChatId = CHAT_PERSONAL) {
            _,
            model,
            fixture ->
            val target = ConversationCodeTarget(fixture.summary.id, 0, "0")
            assertTrue(model.previewStore.openDocumentFullCode(fixture.summary.id, target, 12))
            assertNotNull(model.overlay)
            unavailable.value = setOf(CHAT_PERSONAL)
            awaitCondition {
                model.overlay == null &&
                    model.preview(fixture.summary.id)?.problem == Problem.Missing
            }
            assertNull(model.docReturn)
            resumeWithUnavailable(model, unavailable)
            awaitCondition { model.markdown(fixture.summary.id) != null }
            assertTrue(model.openChecklistVisit(fixture))
            model.closeOverlay()
            assertNotNull(model.docReturn)
            unavailable.value = setOf(CHAT_PERSONAL)
            awaitCondition { model.docReturn == null }
            // Shared-model overlay tracks unavailable threads immediately and recovers cleanly.
            resumeWithUnavailable(model, unavailable, setOf(CHAT_IN_PROJECT))
            awaitCondition { model.markdown(fixture.summary.id) != null }
            startProjectChecklist(model, fixture)
            awaitMissingPreview(model, fixture.checklist.id)
            resumeWithUnavailable(model, unavailable)
            awaitCondition { model.hasText(fixture.checklist.id) }
            unavailable.value = setOf(CHAT_IN_PROJECT)
            awaitMissingPreview(model, fixture.checklist.id)
            assertTrue(model.hasText(fixture.summary.id))
        }
    }

    @Test
    fun closingOverlayClearsOverlaySaveResultWithoutDisturbingRootPreview() =
        withLoadedSummary { _, model, fixture ->
            openChecklistOverlay(model, fixture, overlay = false)
            model.save(fixture.checklist.id) { ByteArrayOutputStream() }
            awaitCondition {
                model.saveResult.value == (fixture.checklist.id to ArtifactSaveResult.Saved)
            }
            model.closeOverlay()
            assertAllNull(model.overlay, model.saveResult.value)
            assertTrue(model.hasText(fixture.summary.id))
            // Closing an overlay that viewed the same ID as the root keeps the root preview intact.
            model.openAndSelectOverlay(
                fixture.summary.id,
                fixture.summary.id,
                openingFocus = "link:self",
                overlay = false,
            )
            model.closeOverlay()
            assertNull(model.overlay)
            assertTrue(model.hasText(fixture.summary.id))
        }

    @Test
    fun closingRevokedOverlayClearsOverlayRevocationSoReopeningCanRecover() {
        val denyChecklist = AtomicBoolean(true)
        withLoadedSummary(
            markdown = "# Summary",
            configure = { api, fixture ->
                api.interceptCommandPath("/api/artifacts/catalog/${fixture.checklist.id}") {
                    if (denyChecklist.get()) httpStatusResponse(403) else null
                }
            },
        ) { _, model, fixture ->
            openChecklistOverlay(model, fixture, awaitLoaded = false)
            awaitCondition { model.preview(fixture.checklist.id)?.problem == Problem.Denied }
            model.closeOverlay()
            assertNull(model.overlay)
            assertNull(model.preview(fixture.checklist.id)?.problem)
            denyChecklist.set(false)
            openChecklistOverlay(model, fixture)
            assertNull(model.preview(fixture.checklist.id)?.problem)
            assertTrue(model.hasText(fixture.summary.id))
        }
    }

    @Test
    fun documentRevisionChangeAndDirectRevocationEvictCachedDocumentScopedOverlayPreviews() {
        val summaryMarkdown = AtomicReference("# Summary v1")
        val denySummary = AtomicBoolean(false)
        withLoadedSummary(
            markdown = null,
            configure = { api, fixture ->
                api.interceptCommandPath("/artifact-bytes/summary") {
                    MockResponse().setBody(summaryMarkdown.get())
                }
                api.interceptCommandPath("/api/artifacts/catalog/${fixture.summary.id}") {
                    if (denySummary.get()) httpStatusResponse(403) else null
                }
            },
        ) { _, model, fixture ->
            val v1Revision = checkNotNull(model.markdown(fixture.summary.id)).revision
            val docScope = artifactDocumentImageScope(fixture.summary.id)
            // Cache a document-scoped overlay preview, close it, then change the parent revision.
            openChecklistOverlay(model, fixture, threadId = docScope)
            model.closeOverlay()
            assertTrue(model.hasText(fixture.checklist.id))
            summaryMarkdown.set("# Summary v2")
            reactivateWithoutCatalog(model)
            awaitSummaryRevisionChange(model, fixture, v1Revision)
            // Reopen a document-scoped overlay, then revoke the parent document directly (403).
            openChecklistOverlay(model, fixture, threadId = docScope)
            denySummary.set(true)
            reactivateWithoutCatalog(model)
            awaitCondition {
                model.overlay == null &&
                    model.preview(fixture.summary.id)?.problem == Problem.Denied &&
                    model.preview(fixture.checklist.id) == null
            }
        }
    }

    @Test
    fun sameIdOverlayDoesNotOverwriteRootSourceChatForFailClosedEviction() {
        val unavailable = MutableStateFlow<Set<String>>(emptySet())
        withLoadedSummary(
            markdown = null,
            unavailable = unavailable,
            sourceChatId = CHAT_PERSONAL,
            selectId = { it.checklist.id },
        ) { _, model, fixture ->
            val selfOverlayVisit =
                model.openAndSelectOverlay(
                    fixture.checklist.id,
                    fixture.checklist.id,
                    openingFocus = "link:self",
                    threadId = artifactDocumentImageScope(fixture.checklist.id),
                )
            // Re-selecting with a different overlay scope must also preserve root ownership.
            model.previewStore.selectForVisit(
                selfOverlayVisit,
                fixture.checklist.id,
                sourceChatId = CHAT_IN_PROJECT,
                overlay = true,
            )
            model.closeOverlay()
            assertNull(model.overlay)
            unavailable.value = setOf(CHAT_PERSONAL)
            awaitMissingPreview(model, fixture.checklist.id)
        }
    }
}
