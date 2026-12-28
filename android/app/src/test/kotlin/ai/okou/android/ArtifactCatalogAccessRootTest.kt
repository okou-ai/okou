package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.annotation.*

private fun ArtifactCatalogRootTestFixture.awaitRelatedChatsConfirmed(
    description: String = "confirmed related chats",
    extra: () -> Boolean = { true },
) {
    val chatResources = chatCatalog
    waitMainIdle(description) {
        val related = chatResources.value.relatedChats.confirmed
        extra() && related?.created != null && related.communicating != null
    }
}

private fun ArtifactCatalogRootTestFixture.assertPredictiveBackCancelThenCommit(
    sliding: SemanticsNodeInteraction,
    duringFirst: () -> Unit = {},
    afterCancel: () -> Unit = {},
    beforeCommit: () -> Unit = {},
) {
    PredictiveBackGesture(compose).apply {
        assertSlides(sliding)
        duringFirst()
        cancel()
        sliding.assertIsDisplayed()
        afterCancel()
        assertSlides(sliding)
        beforeCommit()
        commit()
    }
}

internal class ArtifactCatalogAccessRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h380dp")
    fun chatResourcesResumesTheSameFailedPageAndEvictsOnConfirmedRevocation() {
        val fixture = installFixture { pageSize = 3 }
        val deny = AtomicBoolean(false)
        val releaseFailure = CountDownLatch(1)
        val appendRequests = interceptFirstAppendFailure("3", releaseFailure, deny)
        app.responseGate.countDown()
        val retained = text(fixture.site.title)
        val before =
            releaseLatchesResult(releaseFailure) {
                openChatResources(fixture.sourceTitle)
                awaitText(fixture.summary.title)
                val list = tag("chat_resources_list")
                list.performScrollToKey(fixture.site.id)
                // The related-chats skeleton also changes the list's scroll limit.
                awaitRelatedChatsConfirmed("held append and confirmed related chats") {
                    appendRequests.get() == 1
                }
                list.performScrollToKey("resource-page-feedback")
                compose.waitUntil("chat resources list reaches the bottom", 10_000) {
                    val axis =
                        list
                            .fetchSemanticsNode()
                            .config[SemanticsProperties.VerticalScrollAxisRange]
                    axis.value().let { it > 0f && it == axis.maxValue() }
                }
                retained.displayedBounds()
            }
        assertAppendFailureResumes(before, retained, appendRequests, fixture.slides.title)
        deny.set(true)
        realtime.invalidate(ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)))
        val firstReadError = "You don’t have access to this artifact catalog"
        awaitText(firstReadError)
        assertInitialReadFeedback(firstReadError)
        text(fixture.summary.title).assertDoesNotExist()
        val cache = ChatArtifactCache(workspaceCache)
        waitMainIdle { runBlocking { cache.loadArtifactCatalog(CHAT_PERSONAL) == null } }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h560dp")
    fun workspaceKeepsTheRetainedPageAndResumesItsFailedCursor() {
        val releaseFailure = CountDownLatch(1)
        val fixture = installAndOpen { pageSize = 4 }
        val appendRequests = interceptFirstAppendFailure("4", releaseFailure)
        val retained = text(fixture.slides.title)
        val before =
            releaseLatchesResult(releaseFailure) {
                openArtifactsHub()
                awaitText(fixture.summary.title)
                val list = tag("artifact_list")
                list.performScrollToNode(hasTestTag("artifact_row_skeleton"))
                list.scrollBy(500f)
                retained.displayedBounds()
            }
        assertAppendFailureResumes(before, retained, appendRequests, fixture.image.title)
    }

    private fun interceptFirstAppendFailure(
        cursor: String,
        release: CountDownLatch,
        deny: AtomicBoolean? = null,
    ): AtomicInteger {
        val requests = AtomicInteger()
        interceptPath("/api/artifacts/catalog") { request, respond ->
            when {
                deny?.get() == true -> httpStatusResponse(403)
                request.requestUrl?.queryParameter("cursor") == cursor &&
                    requests.incrementAndGet() == 1 -> {
                    release.waitOrFail()
                    httpStatusResponse(400)
                }
                else -> respond(request)
            }
        }
        return requests
    }

    private fun assertAppendFailureResumes(
        before: DpRect,
        retained: SemanticsNodeInteraction,
        appendRequests: AtomicInteger,
        resumedTitle: String,
    ) {
        val notice = "Couldn’t load more"
        awaitText(notice)
        assertEquals(before, retained.bounds())
        assertEquals(12.dp, text(notice).bounds().top - before.bottom)
        assertEquals(1, appendRequests.get())
        resumeArtifactRoute()
        awaitText(resumedTitle)
        assertEquals(2, appendRequests.get())
        assertEquals(before, retained.bounds())
        text(notice).assertDoesNotExist()
    }

    @Test
    fun chatResourcesClosesAnOpenPreviewWhenConversationAccessIsLost() {
        val fixture = installAndOpen(RESOURCES, clickItem = { it.summary.title })
        awaitText(fixture.summary.title)
        desc("Back to chat resources").assertIsDisplayed()
        app.fixture.historyDetail = { httpStatusResponse(403) }
        compose.runOnIdle { ready.history.invalidateDetail(CHAT_PERSONAL) }
        val unavailable = "This conversation was deleted or is unavailable."
        awaitText(unavailable)
        assertInitialReadFeedback(unavailable)
        assertMissing(text(fixture.summary.title), desc("Back to chat resources"))
        desc("Back").assertIsDisplayed()
    }

    @Test
    fun chatResourcesRechecksAnOpenCatalogAfterRealtimeResync() {
        val removed = AtomicBoolean(false)
        val fixture = installAndOpen(RESOURCES, awaitItem = { it.summary.title })
        interceptPath("/api/artifacts/catalog") { request, respond ->
            if (removed.get()) """{"artifacts":[],"nextCursor":null}""".toJsonResponse()
            else respond(request)
        }
        removed.set(true)
        realtime.invalidate()
        awaitText("No chat resources yet")
        assertDisplayedWithout(tag("content-empty-illustration"), text(fixture.summary.title))
    }

    private fun assertInitialReadFeedback(text: String) {
        val feedback = text(text).assertIsDisplayed().assert(politeLiveRegion)
        val label = feedback.bounds()
        val area = tag("artifact_read_error_area").bounds()
        assertEquals(16.dp, label.left - area.left)
        assertEquals(16.dp, area.right - label.right)
        assertEquals(24.dp, label.top - area.top)
        feedback.assertCatalogTypography(15.sp)
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w400dp-h850dp")
    fun workspaceResumesFailedFilteredEdgeAndKeepsFocusOnArrival() {
        val fixture = ArtifactApiFixture(app.fixture, includeGalleryImages = true)
        fixture.pageSize = 1
        fixture.install()
        val appends = AtomicInteger()
        val releaseList = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        interceptCommands { request, respond ->
            val url = checkNotNull(request.requestUrl)
            if (
                url.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("kind") == "file" &&
                    url.queryParameter("keyword") == "Launch" &&
                    url.queryParameter("cursor") == "1"
            ) {
                when (appends.incrementAndGet()) {
                    1 -> releaseList.waitOrFail()
                    2 -> return@interceptCommands MockResponse().setResponseCode(400)
                    3 -> releaseRetry.waitOrFail()
                }
            }
            respond(request)
        }
        releaseLatches(releaseList, releaseRetry) {
            app.responseGate.signalAndAwait { awaitText(fixture.sourceTitle) }
            openArtifactsHub()
            selectArtifactFilter("Files")
            val query = tag("chat_search_query")
            query.replaceTextAndExpect("Launch") { awaitText(fixture.summary.title) }
            compose.waitUntil(5_000) { appends.get() >= 1 }
            text(fixture.summary.title).clickAndExpect { awaitText("Couldn’t load more") }
            assertPassiveStatus("Couldn’t load more")
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(2, appends.get())
            resumeArtifactRoute()
            compose.waitUntil(5_000) { appends.get() >= 3 }
            val focused = desc("Back to artifacts")
            focused.focus()
            assertPassiveEdgeLoader("Loading more artifacts…")
            assertMissing("Loading more artifacts…")
            releaseRetry.countDown()
            val next = awaitPagingActions(fixture.summary.title)
            assertDisplayedWithout(focused.assertIsFocused(), desc("Loading more artifacts…"))
            pageForward(next)
            val matcher =
                hasTestTag("artifact_image_transform") and
                    hasContentDescription(fixture.galleryImages.first().title)
            waitExists(matcher, 5_000)
            backToArtifacts()
            text(fixture.summary.title).assertDisplayedAndFocused()
            assertArtifactFilterSelected("Files")
            query.assertTextContains("Launch")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h850dp")
    fun chatResourcesContinuesTheCanceledCursorAfterReturningToTheForeground() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 1
        fixture.install()
        val appends = AtomicInteger()
        val releaseOld = CountDownLatch(1)
        interceptCommands { request, respond ->
            val url = checkNotNull(request.requestUrl)
            if (
                url.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("chatThreadId") == CHAT_PERSONAL &&
                    url.queryParameter("cursor") == "1" &&
                    appends.incrementAndGet() <= 2
            )
                releaseOld.waitOrFail()
            respond(request)
        }
        releaseLatches(releaseOld) {
            app.responseGate.countDown()
            openChatResources(fixture.sourceTitle)
            awaitText(fixture.checklist.title)
            compose.waitUntil(5_000) { appends.get() >= 1 }
            text(fixture.checklist.title).performClick()
            compose.waitUntil(5_000) { appends.get() >= 2 }
            waitDesc("Loading more artifacts…", 5_000)
            assertMissing("Loading more artifacts…")
            val model = ready.chatArtifacts
            val visit = checkNotNull(model.previewVisit)
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            waitMainIdle("stopped preview continuation is canceled", 5_000) {
                !model.active && visit.edge == ArtifactPreviewEdge.Idle
            }
            assertEquals(2, appends.get())
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5_000) { appends.get() >= 3 }
            awaitText("Check the release notes", partial = true)
            pageForward(awaitPagingActions(fixture.checklist.title))
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(3, appends.get())
        }
    }

    private fun awaitPagingActions(title: String): SemanticsNodeInteraction {
        val target =
            hasContentDescription(title) and
                SemanticsMatcher("has paging actions") {
                    it.config.getOrNull(SemanticsActions.CustomActions)?.isNotEmpty() == true
                }
        return awaitMatch(target, 5_000)
    }

    private fun pageForward(page: SemanticsNodeInteraction) {
        val action = page.customActions().single()
        compose.runOnIdle { assertTrue(action.action()) }
    }

    private fun assertPassiveStatus(label: String) {
        text(label).assertIsDisplayed().assertHasNoClickAction().assert(politeLiveRegion)
    }

    private fun assertPassiveEdgeLoader(description: String) {
        desc(description).assertIsDisplayed().assertHasNoClickAction().assert(politeLiveRegion)
    }

    private fun installRelatedChats(
        fixture: ArtifactApiFixture,
        communicationStatus: AtomicInteger = AtomicInteger(200),
    ) {
        fixture.install()
        installSecondChat(fixture.sourceTitle, "Handoff conversation")
        interceptChatRelations(
            children = {
                """{"items":[{"id":"$CHAT_PERSONAL","threadId":"$CHAT_IN_PROJECT","title":"Original title","status":"idle","sourceRunId":"$CHAT_PERSONAL","createdAt":"2026-01-01T00:00:00Z"}]}"""
                    .toJsonResponse()
            },
        ) {
            if (communicationStatus.get() != 200) httpStatusResponse(communicationStatus.get())
            else
                """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Handoff conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}"""
                    .toJsonResponse()
        }
    }

    @Test
    fun hubVideoSourceChatBackWaitsForCommitBeforeRetryingThePoster() {
        val reads = AtomicInteger()
        val details = AtomicInteger()
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    details.incrementAndGet()
                    val detail = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                    detail.put("sourceChatThreadId", CHAT_PERSONAL)
                    detail.getJSONObject("file").put("previewImageUrl", "/artifacts/poster0001.png")
                    detail.toString().toJsonResponse()
                }
                "/api/artifact-references/poster0001.png" ->
                    httpStatusResponse(404).also { reads.incrementAndGet() }
                else -> respond(request)
            }
        }
        openCatalogVideo(fixture)
        waitMainIdle("initial poster request", 8_000) { reads.get() > 0 }
        openArtifactActions()
        clickAfter("View source conversation")
        val chat = tag("conversation").assertIsDisplayed()
        val before = reads.get()
        val beforeDetails = details.get()
        assertPredictiveBackCancelThenCommit(
            chat,
            duringFirst = { desc("Play", useUnmergedTree = true).assertExists() },
            afterCancel = { assertEquals(before, reads.get()) },
        ) {
            assertEquals(before, reads.get())
            assertEquals(beforeDetails, details.get())
        }
        desc("Play").assertIsDisplayed()
        waitMainIdle("poster request after return", 8_000) { reads.get() > before }
    }

    @Test
    fun relatedChatsDeduplicateAndReturnToTheResourcesList() {
        val fixture = ArtifactApiFixture(app.fixture)
        val communicationStatus = AtomicInteger(200)
        installRelatedChats(fixture, communicationStatus)
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText("Handoff conversation")
        assertMissing("Original title")
        text("Handoff conversation").assertHeightIsAtLeast(56.dp).performClick()
        tag("chat_artifact_resources").assertDoesNotExist()
        val chat = tag("conversation").assertIsDisplayed()
        val underlay = unmergedTag("chat_artifact_resources")
        assertPredictiveBackCancelThenCommit(
            chat,
            duringFirst = {
                underlay.assertExists()
                tag("chat_artifact_resources").assertDoesNotExist()
            },
            afterCancel = { underlay.assertDoesNotExist() },
            beforeCommit = { underlay.assertExists() },
        )
        awaitText("Related chats")
        assertDisplayed("Handoff conversation")
        communicationStatus.set(400)
        realtime.invalidate()
        val failure = "Couldn’t load related chats"
        awaitText(failure)
        node(hasText(failure) and inTag("artifact_refresh_feedback")).assertIsDisplayed()
        assertDisplayed("Handoff conversation")
        communicationStatus.set(403)
        realtime.invalidate()
        waitTextGone("Handoff conversation")
        awaitText("Related chats are no longer available")
        assertMissing("Handoff conversation")
    }

    @Test
    fun compactPreviewDismissesTheCatalogNoticeWithoutRepeatingItOnBack() {
        val fixture = openCatalog()
        failCatalogRefresh()
        awaitText(REFRESH_FAILURE)
        val row = text(fixture.summary.title)
        row.performClick()
        val back = desc("Back to artifacts").assertIsDisplayed()
        text(REFRESH_FAILURE).assertDoesNotExist()
        back.clickAndExpect { row.assertIsDisplayed().assertIsNotFocused() }
        text(REFRESH_FAILURE).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun splitPreviewKeepsTheNoticeInTheStillVisibleCatalog() {
        val fixture = openCatalog()
        failCatalogRefresh()
        awaitText(REFRESH_FAILURE)
        text(fixture.summary.title).performClick()
        assertDisplayed(desc("Back to artifacts"), text(REFRESH_FAILURE))
    }

    @Test
    fun resourceListWaitsForBackToCommitBeforePaging() {
        val fixture =
            installAndOpen(RESOURCES, clickItem = { it.summary.title }) {
                pageSize = 2
                removedCatalogIds = setOf(site.id, slides.id)
            }
        val preview = desc("Back to chat resources")
        awaitPreview(fixture.summary.title)
        // A refresh adds a second page while the file covers the list.
        val catalog = chatCatalog
        fixture.removedCatalogIds = emptySet()
        realtime.invalidate()
        waitMainIdle { catalog.value.page?.nextCursor == "2" }
        val nextPage = CHAT_PERSONAL to "2"
        assertPredictiveBackCancelThenCommit(
            preview,
            duringFirst = { unmergedTag("chat_resources_list").assertExists() },
            afterCancel = { assertTrue(nextPage !in fixture.catalogScopes) },
        ) {
            compose.runOnIdle {
                assertNull(catalog.value.reading)
                assertEquals("2", catalog.value.page?.nextCursor)
            }
        }
        awaitText(fixture.slides.title)
        assertEquals(1, fixture.catalogScopes.count { it == nextPage })
    }

    @Test
    fun staleChatResourcesRestoreWhileSyncingAndRefreshFailureKeepsRows() {
        val fixture = installAndOpen()
        val item = ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, 1_000)
        val cache = ChatArtifactCache(workspaceCache)
        val refreshing = desc("Syncing chat resources")
        val resource = text(item.title)
        val (resourceBounds, _) =
            openSeededWithFailedRefresh(fixture, listOf(item), ageMinutes = 11) {
                awaitText(item.title)
                refreshing.assertIsDisplayed()
                val progress = refreshing.bounds()
                val bounds = resource.bounds()
                assertTrue(progress.bottom <= bounds.top)
                bounds
            }
        awaitText(REFRESH_FAILURE)
        resource.assertIsDisplayed()
        assertEquals(resourceBounds, resource.bounds())
        val pane = tag("chat_resources_list").bounds()
        val snackbar = tag("artifact_refresh_feedback").bounds()
        assertEquals(8.dp, pane.bottom - snackbar.bottom)
        refreshing.assertDoesNotExist()
        val actual = runBlocking { cache.loadArtifactCatalog(CHAT_PERSONAL)?.page?.items?.single() }
        assertEquals(item, actual)
    }

    @Test
    fun refreshingACachedChatRowKeepsThePendingDeleteAndItsFailure() {
        val fresh = CountDownLatch(1)
        val deleting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val api = installAndOpen { beforeCatalog = { fresh.waitOrFail(15) } }
        val cached = ArtifactItem(api.checklist.id, api.checklist.title, ArtifactKind.File, 1_000)
        seedChatCatalog(listOf(cached), ageMinutes = 1)
        val path = "/api/artifacts/catalog/${cached.id}"
        failPath(path, 403, oneShot = true, latch = release, onHit = { deleting.countDown() })
        releaseLatches(fresh, release) {
            openChatResources(api.sourceTitle)
            actionsFor(cached.title)
            clickAfter("Delete")
            awaitText("Delete artifact?")
            text("Delete").clickAndExpect { awaitLatch(deleting, "delete request started") }
            fresh.countDown()
            waitMainIdle("live catalog confirms the cached row's owner") {
                chatCatalog.value.page?.items?.any { it.id == cached.id && it.isOwner == true } ==
                    true
            }
            text("Cancel").assertIsNotEnabled()
            release.signalAndAwait { awaitText("Couldn’t delete artifact.") }
            text("Delete").assertIsEnabled()
        }
    }

    @Test
    fun previewContinuesFromTheCachedChatCatalogCursorWhileTheFreshReadIsPending() {
        val fixture = ArtifactApiFixture(app.fixture)
        val fresh = CountDownLatch(1)
        val continuation = CopyOnWriteArrayList<Pair<String?, String?>>()
        fixture.beforeCatalog = { request ->
            val url = checkNotNull(request.requestUrl)
            val cursor = url.queryParameter("cursor")
            val direction = url.queryParameter("direction")
            if (cursor == null) {
                assertEquals(null, direction)
                fresh.waitOrFail(15)
            } else continuation.add(cursor to direction)
        }
        installAndOpen(fixture = fixture)
        val cached =
            ArtifactItem(fixture.checklist.id, fixture.checklist.title, ArtifactKind.File, 1_000)
        seedChatCatalog(listOf(cached), ageMinutes = 1, cursor = "1")
        releaseLatches(fresh) {
            openChatResources(fixture.sourceTitle)
            clickAfter(fixture.checklist.title)
            val current =
                hasContentDescription(fixture.checklist.title) and hasCustomAction("Next item")
            waitExists(current, 8_000)
            assertEquals(listOf("1" to null), continuation.toList())
            val action = node(current).customActions().single { it.label == "Next item" }
            compose.runOnIdle { assertTrue(action.action()) }
            awaitText("Positioning:", partial = true)
            tag("artifact_preview_title").assertTextEquals(fixture.summary.title)
        }
    }

    @Test
    fun recentlyConfirmedEmptyChatCatalogRemainsVisibleThroughRefreshFailure() {
        val fixture = installAndOpen()
        val empty = "No chat resources yet"
        val art = tag("content-empty-illustration")
        val (_, respond) =
            openSeededWithFailedRefresh(fixture, emptyList(), ageMinutes = 9) {
                awaitText(empty)
                assertDisplayedWithout(art, desc("Syncing chat resources"))
                assertFalse(hasSkeletons())
            }
        awaitText(REFRESH_FAILURE)
        assertDisplayed(text(empty), art, tag("artifact_refresh_feedback"))
        app.fixture.commandResponse = respond
        resumeArtifactRoute()
        awaitText(fixture.summary.title)
        assertMissing(empty, REFRESH_FAILURE)
        art.assertDoesNotExist()
    }

    private fun openCatalog() = installAndOpen(HUB, awaitItem = { it.summary.title })

    private fun failCatalogRefresh() {
        failPath("/api/artifacts/catalog", 400, oneShot = true)
        resumeArtifactRoute()
    }

    private fun <T> openSeededWithFailedRefresh(
        fixture: ArtifactApiFixture,
        items: List<ArtifactItem>,
        ageMinutes: Int,
        whilePending: () -> T,
    ): Pair<T, (RecordedRequest) -> MockResponse?> {
        seedChatCatalog(items, ageMinutes = ageMinutes)
        val release = CountDownLatch(1)
        val respond = failPath("/api/artifacts/catalog", 400, latch = release)
        return releaseLatchesResult(release) {
            openChatResources(fixture.sourceTitle)
            whilePending()
        } to respond
    }

    private fun seedChatCatalog(
        items: List<ArtifactItem>,
        ageMinutes: Int,
        cursor: String? = null,
    ) {
        waitMainIdle { compose.activity.sessionModel().uiState.value.ready != null }
        val page = ArtifactPage(items, cursor)
        val confirmed =
            ConfirmedArtifactCatalog(page, System.currentTimeMillis() - ageMinutes * 60_000L)
        runBlocking {
            ChatArtifactCache(workspaceCache)
                .saveArtifactCatalog(CHAT_PERSONAL, confirmed, appendedTo = null)
        }
    }

    @Test
    @KeyboardInput
    @Config(
        qualifiers = "en-rUS-w400dp-h560dp",
        application = ArtifactWorkflowResourcesApplication::class,
    )
    fun workflowResourcesRefreshCachedAuthorityAndRestoreTheActivatedRow() {
        val firstRead = CountDownLatch(1)
        releaseLatches(firstRead) {
            val command = "release-review"
            val requestCount = AtomicInteger()
            val workflowVisible = AtomicBoolean(true)
            val (artifacts, workflows) =
                setupWorkflowResources("   ", seedTitle = "   ", interceptRelations = true) {
                    request,
                    respond ->
                    if (request.requestUrl?.encodedPath == "/api/workflows") {
                        if (requestCount.incrementAndGet() == 1) firstRead.await()
                        if (workflowVisible.get()) respond(request) else "[]".toJsonResponse()
                    } else respond(request)
                }
            assertEquals(0, requestCount.get())
            openChatResources(artifacts.sourceTitle)
            awaitSyncing { requestCount.get() == 1 }
            awaitText(artifacts.slides.title)
            val list = tag("chat_resources_list")
            list.performScrollToNode(hasText("Workflows"))
            node(hasText("Workflows") and hasClickAction()).assertIsDisplayed()
            desc("Syncing chat resources").assertIsDisplayed()
            firstRead.signalAndAwait { awaitText(command) }
            node(hasText("Workflows") and hasClickAction()).assertDoesNotExist()
            assertMissing("Historical workflow title")
            // Measure after the independent related-chats section has settled.
            awaitRelatedChatsConfirmed()
            val workflowRow = hasText(command) and inTag("chat_resources_list")
            list.performScrollToNode(hasText(command))
            val row = node(workflowRow)
            val bounds = row.focus().assertIsFocused().bounds()
            val listBounds = list.bounds()
            assertEquals(listBounds.left + 16.dp, bounds.left)
            assertEquals(listBounds.right - 16.dp, bounds.right)
            row.clickAndExpect { awaitText(workflows.ruleTitle) }
            tag("workflow_tab_automations").assertIsSelected()
            compose.pressBackAndExpect { waitExists(workflowRow and isFocused()) }
            assertEquals(bounds, row.assertIsFocused().bounds())
            workflowVisible.set(false)
            realtime.invalidate()
            waitTextGone(command)
            list.performScrollToNode(hasText("Slack"))
            assertDisplayedWithout("Slack", "Previously triggered workflows")
        }
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun workflowResourcesRecheckAfterResyncDuringAnOlderRead() {
        val workflowVisible = AtomicBoolean(true)
        val workflowReads = AtomicInteger()
        val releaseFirstRead = CountDownLatch(1)
        val forbidden = """{"error":{"code":"FORBIDDEN","message":"Workflows unavailable"}}"""
        val (artifacts, workflows) =
            setupWorkflowResources("Weekly release workflow", "Weekly release workflow") { req, resp
                ->
                if (req.requestUrl?.encodedPath == "/api/workflows") {
                    val res =
                        if (workflowVisible.get()) resp(req) else forbidden.toJsonResponse(403)
                    if (workflowReads.incrementAndGet() == 1) releaseFirstRead.await()
                    res
                } else resp(req)
            }
        releaseLatches(releaseFirstRead) {
            openChatResources(artifacts.sourceTitle)
            awaitSyncing { workflowReads.get() == 1 }
            awaitText(artifacts.summary.title)
            tag("chat_resources_list").performScrollToNode(hasText(workflows.releaseTitle))
            text(workflows.releaseTitle).assertIsDisplayed()
            val artifactReads = artifacts.catalogScopes.size
            workflowVisible.set(false)
            realtime.invalidate()
            compose.waitUntil(10_000) {
                hasAny(hasTestTag("chat_resources_list")) &&
                    artifacts.catalogScopes.size > artifactReads
            }
            assertEquals(1, workflowReads.get())
            releaseFirstRead.signalAndAwait { waitTextGone(workflows.releaseTitle) }
            assertEquals(2, workflowReads.get())
            assertDisplayed("Slack")
        }
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun resourcesQueuesRefreshFailuresAndRetiresDisplayedFeedbackOnPreview() {
        val releaseArtifacts = CountDownLatch(1)
        val releaseRelated = CountDownLatch(1)
        releaseLatches(releaseArtifacts, releaseRelated) {
            val failing = AtomicBoolean(false)
            val (artifacts, workflows) =
                setupWorkflowResources(
                    "Weekly release workflow",
                    interceptRelations = true,
                    communications = {
                        if (failing.get())
                            httpStatusResponse(400).also { releaseRelated.waitOrFail() }
                        else EMPTY_ITEMS_JSON.toJsonResponse()
                    },
                ) { request, respond ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog" ->
                            if (failing.get())
                                httpStatusResponse(400).also { releaseArtifacts.waitOrFail() }
                            else respond(request)
                        "/api/workflows" ->
                            if (failing.get()) httpStatusResponse(400) else respond(request)
                        else -> respond(request)
                    }
                }
            openChatResources(artifacts.sourceTitle)
            awaitText(artifacts.summary.title)
            val catalog = chatCatalog
            waitIdle(8_000) {
                val state = catalog.value
                state.workflows.confirmedIds == setOf(WORKFLOW_RELEASE) &&
                    state.relatedChats.confirmed?.communicating != null &&
                    state.reading == null
            }
            val host = inTag("artifact_refresh_feedback")
            val workflowFailure = "Couldn’t load related workflows"
            val relatedFailure = "Couldn’t load related chats"
            failing.set(true)
            realtime.invalidate()
            waitExists(hasText(workflowFailure) and host, 8_000)
            releaseArtifacts.countDown()
            waitIdle(8_000) { catalog.value.refreshFailure != null }
            assertDisplayedWithout(text(workflowFailure), text(REFRESH_FAILURE))
            advanceAndExpect(5_500) { waitExists(hasText(REFRESH_FAILURE) and host, 8_000) }
            tag("chat_resources_list").performScrollToNode(hasText(workflows.releaseTitle))
            text(workflows.releaseTitle).assertIsDisplayed()
            tag("chat_resources_list").performScrollToNode(hasText(artifacts.summary.title))
            text(artifacts.summary.title).performClick()
            val back = desc("Back to chat resources").assertIsDisplayed()
            releaseRelated.countDown()
            waitIdle(8_000) { catalog.value.relatedChats.refreshFailure != null }
            back.clickAndExpect { waitExists(hasText(relatedFailure) and host, 8_000) }
            assertMissing(workflowFailure, REFRESH_FAILURE)
            failing.set(false)
            realtime.invalidate()
            waitGone(hasText(relatedFailure), 8_000)
            assertMissing("Related chats")
        }
    }

    private fun setupWorkflowResources(
        releaseTitle: String,
        seedTitle: String? = null,
        interceptRelations: Boolean = false,
        communications: () -> MockResponse = { EMPTY_ITEMS_JSON.toJsonResponse() },
        onCommand: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ): Pair<ArtifactApiFixture, WorkflowApiFixture> {
        val artifacts = installFixture()
        val workflows =
            WorkflowApiFixture(chats = app.fixture).apply { this.releaseTitle = releaseTitle }
        interceptCommands(onCommand)
        if (interceptRelations) interceptChatRelations(communications = communications)
        installAutomationHistory()
        app.responseGate.countDown()
        if (seedTitle != null) {
            awaitText(artifacts.sourceTitle)
            seedAutomationResources(seedTitle)
        }
        return artifacts to workflows
    }

    private fun awaitSyncing(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            hasAny(hasContentDescription("Syncing chat resources")) && condition()
        }

    private fun seedAutomationResources(workflowTitle: String) = runBlocking {
        val store = workspaceCache
        val checkpoint =
            ConversationHistorySync(app.fixture.service.conversation)
                .synchronize(CHAT_PERSONAL, null)
        val now = System.currentTimeMillis()
        store.saveHistory(checkpoint, now)
        val items = listOf(WorkflowResource(WORKFLOW_RELEASE, workflowTitle))
        val resources = ConfirmedWorkflowResources(items, now - 11 * 60_000)
        ChatArtifactCache(store).saveWorkflowResources(resources)
    }

    private fun installAutomationHistory() {
        val before = app.fixture.historyRows
        app.fixture.historyCatchUp = { emptyCatchUpResponse() }
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Historical workflow title"},{"type":"source","kind":"slack"}]}}"""
        val launch = historyEventWire(HISTORY_RUN, 1, type = "input.automation", payload = payload)
        val completed = completedEventWire()
        app.fixture.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) before(request)
            else {
                val rows =
                    if ((url.queryParameter("sinceSeqId")?.toLong() ?: 0L) == 0L)
                        "$launch,$completed"
                    else ""
                historyRowsResponse(rows)
            }
        }
    }
}
