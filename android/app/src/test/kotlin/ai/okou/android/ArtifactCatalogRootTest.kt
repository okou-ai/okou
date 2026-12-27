package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.content.Intent
import android.os.*
import android.text.format.DateFormat
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import java.io.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class ArtifactCatalogRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @KeyboardInput
    fun emptyCatalogActionsRestoreFocusAndKeepTheSelectedTypeWhenClearing() {
        val fixture =
            installAndOpen(HUB, awaitItem = { it.checklist.title }) {
                removedCatalogIds = setOf(slides.id)
            }
        selectArtifactFilter("Files")
        val query = search("no matching artifact")
        awaitText("No matching artifacts")
        val title = unmergedText("No matching artifacts").bounds()
        val list = tag("artifact_list").bounds()
        val art = tag("content-empty-illustration").displayedBounds()
        assertEquals(list.cx, title.cx, 1f)
        assertEquals(16f, (title.top - art.bottom).value, 1f)
        clickCatalogEmptyAction("Clear search")
        awaitText(fixture.checklist.title)
        query.assertIsFocused()
        assertEquals("", query.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertArtifactFilterSelected("Files")
        assertDisplayed("Yesterday")
        selectArtifactFilter("Presentations")
        awaitText("No artifacts of this type")
        clickCatalogEmptyAction("Show all")
        awaitText(fixture.checklist.title)
        assertArtifactFilterSelected("All")
        tag("artifact_type_filter").assertIsFocused()
    }

    private fun clickCatalogEmptyAction(label: String) {
        val action = text(label).assertHeightIsAtLeast(48.dp)
        val text = unmergedText(label)
        text.assertCatalogTypography(15.sp, FontWeight.SemiBold)
        val bounds = action.bounds()
        val labelBounds = text.bounds()
        val startInset = labelBounds.left - bounds.left
        val endInset = bounds.right - labelBounds.right
        assertTrue(startInset >= 12.dp && endInset >= 12.dp)
        assertTrue(abs((startInset - endInset).value) <= 1f)
        action.performClick()
    }

    private fun awaitDebouncedCatalogSearch(
        query: ArtifactQuery,
        conditionDescription: String,
        condition: (ArtifactCatalogState) -> Boolean,
    ) {
        val catalog = artifactModel.observeCatalog(query)
        waitMainIdle("catalog starts ${query.keyword} search") {
            catalog.value.let { it.reading != null || condition(it) }
        }
        if (catalog.value.reading != null)
            shadowOf(Looper.getMainLooper())
                .idleFor(ArtifactCatalogSearchDebounceMillis, TimeUnit.MILLISECONDS)
        waitMainIdle(conditionDescription) { condition(catalog.value) }
    }

    @Test
    @KeyboardInput
    @Config(fontScale = 1.5f, qualifiers = "en-rUS-w840dp-h820dp")
    fun wideCatalogRevealsKeyboardFiltersAndKeepsFocusOnTheActivatedResult() {
        val fixture = installAndOpen(HUB, includeVideo = true, awaitItem = { it.checklist.title })
        selectArtifactFilter("Presentations")
        awaitText(fixture.slides.title)
        val query = tag("chat_search_query")
        query.focus().replaceTextAndExpect("launch") { query.assertTextContains("launch") }
        awaitDebouncedCatalogSearch(
            ArtifactQuery(ArtifactFilter.Presentations, "launch"),
            "catalog shows the committed presentation search",
        ) {
            it.page?.items?.singleOrNull()?.id == fixture.slides.id && it.reading == null
        }
        val row = node(hasText(fixture.slides.title) and hasClickAction())
        row.focus().press(Key.Enter)
        awaitUrl(::loadedWebsiteUrl)
        row.assertIsFocused().assertIsSelected()
        query.performTextReplacement("")
        selectArtifactFilter("All")
        awaitText(fixture.checklist.title)
        desc(fixture.slides.title).assertExists()
        // Fill the eight-entry cache while the preview is open. Only the last search needs UI.
        val model = artifactModel
        repeat(7) { index ->
            val other = ArtifactQuery(keyword = "other query $index")
            val catalog = model.observeCatalog(other)
            compose.runOnUiThread { model.query(other, debounce = false) }
            waitMainIdle("catalog confirms ${other.keyword}") {
                catalog.value.let { it.page != null && it.reading == null }
            }
        }
        val empty = ArtifactQuery(keyword = "no matching artifact")
        query.performTextReplacement(empty.keyword)
        awaitDebouncedCatalogSearch(empty, "changed search is confirmed") {
            it.page?.items?.isEmpty() == true && it.reading == null
        }
        awaitText("No matching artifacts")
        val refresh = CountDownLatch(1)
        fixture.beforeCatalog = { request ->
            if (request.requestUrl?.queryParameter("keyword") == "launch") refresh.await()
        }
        releaseLatches(refresh) {
            backToArtifacts()
            assertArtifactFilterSelected("Presentations")
            query.assertTextContains("launch")
            row.assertIsFocused()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogUsesTheDesignedDateSpacingAndRowAlignment() {
        val fixture = installAndOpen(HUB, awaitItem = { it.checklist.title })
        val first = text(fixture.checklist.title).bounds()
        val title = unmergedText(fixture.checklist.title).bounds()
        val today = text("Today").displayedBounds()
        val filtersNode = tag("search_type_Artifacts")
        val filters = filtersNode.bounds()
        val filtersTouchBottom =
            with(compose.density) {
                filtersNode.fetchSemanticsNode().touchBoundsInRoot.bottom.toDp()
            }
        assertEquals(OkouControl.chipHeight, filters.height)
        assertEquals(8.dp, today.top - filtersTouchBottom)
        assertEquals(14.dp, today.top - filters.bottom)
        val nextDay = text("Yesterday").displayedBounds()
        val slidesDay = text(olderArtifactHeading(fixture.slides)).displayedBounds()
        val imageDay = text(olderArtifactHeading(fixture.image)).displayedBounds()
        assertEquals("Title bounds $title in row $first", 72.dp, first.height)
        assertTrue(title.top - first.top >= 10.dp)
        assertEquals(72.dp, title.left - first.left)
        assertEquals(8.dp, first.top - today.bottom)
        assertEquals(12.dp, nextDay.top - first.bottom)
        assertEquals(first.left, today.left)
        assertEquals(today.left, nextDay.left)
        assertTrue(nextDay.top < slidesDay.top && slidesDay.top < imageDay.top)
        assertEquals(today.left, slidesDay.left)
        assertEquals(today.left, imageDay.left)
    }

    @Test
    fun catalogRegroupsExistingRowsWhenTheDeviceTimeZoneChanges() {
        val original = TimeZone.getDefault()
        val utcHour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.HOUR_OF_DAY)
        // Put the current time near 18:00 and the fixture's 10:20 entry before the new midnight.
        val hours = 18 - utcHour
        fun zone(offset: Int) = TimeZone.getTimeZone("GMT%+03d:00".format(Locale.ROOT, offset))
        try {
            TimeZone.setDefault(zone(hours))
            val fixture = installAndOpen(HUB, awaitItem = { it.checklist.title })
            assertDisplayed("Today")
            val requests = fixture.catalogQueries.size
            compose.runOnIdle {
                TimeZone.setDefault(zone(hours - 12))
                app.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            waitTextGone("Today")
            val yesterday = text("Yesterday").bounds()
            assertTrue(text(fixture.checklist.title).bounds().top >= yesterday.bottom)
            assertEquals(requests, fixture.catalogQueries.size)
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstDisplayAndSourceReturnUseTheNativeCatalogAndReferenceAuthority() {
        val firstPage = CountDownLatch(1)
        val fixture = installFixture { beforeCatalog = { firstPage.await() } }
        app.responseGate.countDown()
        releaseLatches(firstPage) {
            awaitText(fixture.sourceTitle)
            assertTrue(fixture.catalogQueries.isEmpty())
            openArtifactsHub()
            assertDisplayed(tag("artifact_catalog"), desc("Search"))
            text(fixture.summary.title).assertDoesNotExist()
        }
        awaitText(fixture.summary.title)
        assertShown("Today", "Yesterday", olderArtifactHeading(fixture.slides))
        text(fixture.summary.title).assertHeightIsAtLeast(72.dp)
        tag("chat_search_query").performTextReplacement("Product launch")
        waitGone(hasText(fixture.checklist.title))
        awaitText(fixture.summary.title)
        assertDisplayed("Yesterday")
        text(fixture.summary.title).performClick()
        tag("artifact_preview_title").assertTextEquals(fixture.summary.title)
        awaitFileAction("Details")
        assertMissing("Save file")
        text("Details").performClick()
        // What the page's header used to say is kept in the sheet.
        awaitText("Preview only")
        text(fixture.sourceTitle).assertIsDisplayed()
        pressDialogBack()
        waitGone(hasText("Preview only"))
        openSource()
        tag("conversation").assertIsDisplayed()
        backToPreview()
        awaitSource()
        backToArtifacts()
        awaitText(fixture.summary.title)
        text(fixture.checklist.title).assertDoesNotExist()
        assertTrue(fixture.catalogQueries.contains(null to "Product launch"))
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w400dp-h360dp")
    fun compactCatalogRestoresTheScrolledSearchResultAfterPreview() {
        val fixture = installAndOpen(HUB, awaitItem = { it.checklist.title })
        val query = search("launch")
        waitGone(hasText(fixture.checklist.title))
        awaitText(fixture.summary.title)
        val image = text(fixture.image.title)
        val list = tag("artifact_list")
        assertDisplayed("Yesterday")
        val dateHeading = olderArtifactHeading(fixture.image)
        list.performScrollToNode(hasText(dateHeading))
        text(dateHeading).assertIsDisplayed()
        list.performScrollToNode(hasText(fixture.image.title))
        val imageClock =
            DateFormat.getTimeFormat(compose.activity)
                .format(Date.from(Instant.parse(fixture.image.date)))
        image.assertTextContains("Image · $imageClock")
        val rowBounds = image.focus().assertIsFocused().bounds()
        image.clickAndExpect { waitDesc(fixture.image.title) }
        backToArtifacts()
        query.assertTextContains("launch").assertIsNotFocused()
        assertEquals(rowBounds, image.assertIsFocused().bounds())
    }

    private fun olderArtifactHeading(item: ArtifactApiFixture.Item): String {
        val zone = ZoneId.systemDefault()
        val day = Instant.parse(item.date).atZone(zone).toLocalDate()
        val skeleton = if (day.year == LocalDate.now(zone).year) "MMMd" else "yMMMd"
        val pattern = DateFormat.getBestDateTimePattern(Locale.US, skeleton)
        return day.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
    }

    @Test
    fun touchBackFromAnArtifactKeepsTheDirectorySearchUnfocused() {
        val fixture = installAndOpen(HUB, awaitItem = { it.summary.title })
        text(fixture.summary.title).clickAndExpect { awaitPreview(fixture.summary.title) }
        backToArtifacts()
        text(fixture.summary.title).assertIsDisplayed().assertIsNotFocused()
        tag("search_type_Artifacts").assertIsSelected().assertIsNotFocused()
        tag("chat_search_query").assertIsNotFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun openingTheSourceConversationLeavesFindAndBackRestoresThePreview() {
        val fixture = installAndOpen(CHAT, awaitItem = { "Native history reply" })
        openChatAction("Find messages")
        val find = tag("conversation_find").assertIsDisplayed()
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        openSource()
        find.assertDoesNotExist()
        assertDisplayed("Native history reply")
        openChatAction("Find messages")
        find.assertIsDisplayed()
        compose.pressBackAndExpect { find.assertDoesNotExist() }
        openChatAction("Chat resources")
        tag("chat_artifact_resources").assertIsDisplayed()
        compose.pressBackAndExpect { tag("chat_artifact_resources").assertDoesNotExist() }
        backToPreview()
        awaitSource()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun catalogBackKeepsFindWithoutReplayingKeyboardFocus() {
        installAndOpen(CHAT, awaitItem = { "Native history reply" })
        openChatAction("Find messages")
        val query = tag("conversation_find_query")
        query.assertIsFocused().performTextReplacement("Native history")
        waitExists(hasFindMatchCount(1))
        openArtifactsHub()
        assertToolbarButtonSize("Back")
        leaveArtifactsHub()
        query.assertTextContains("Native history").assertIsNotFocused()
        waitExists(hasFindMatchCount(1))
        val result = text("Native history reply")
        result.clickAndExpect { waitTag("conversation_find_hit") }
        clickBackAndExpect { waitExists(hasFindMatchCount(1)) }
        result.assertIsFocused()
        openArtifactsHub()
        leaveArtifactsHub()
        query.assertTextContains("Native history").assertIsNotFocused()
        waitExists(hasFindMatchCount(1))
        result.assertIsNotFocused()
    }

    private fun checkSaveFileAction(enabled: Boolean? = null, close: Boolean = false) {
        awaitFileAction("Save file")
        when (enabled) {
            true -> text("Save file").assertIsEnabled()
            false -> text("Save file").assertIsNotEnabled()
            null -> text("Save file").assertIsDisplayed()
        }
        if (close) closeArtifactActions()
    }

    private fun saveChecklist(
        fixture: ArtifactApiFixture,
        openDestination: () -> OutputStream,
    ): Unit = compose.runOnIdle { artifactModel.save(fixture.checklist.id, openDestination) }

    private fun ByteArrayOutputStream.assertChecklistSaved(fixture: ArtifactApiFixture) =
        assertEquals(fixture.checklistBody, toString(Charsets.UTF_8.name()))

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideFiltersKeepThePreviewAndDownloadRechecksTheGrant() {
        val fixture = installAndOpen(HUB, awaitItem = { it.image.title }) { pageSize = 2 }
        assertTrue(fixture.catalogQueries.size >= 3)
        text(fixture.checklist.title).clickAndExpect { awaitFileAction("Save file") }
        closeArtifactActions()
        val previewTitle = tag("artifact_preview_title").assertTextEquals(fixture.checklist.title)
        selectArtifactFilter("Images")
        waitMainIdle { fixture.catalogQueries.contains("image" to null) }
        previewTitle.assertTextEquals(fixture.checklist.title).assertIsDisplayed()
        checkSaveFileAction(close = true)
        val model = artifactModel
        fun awaitSaveResult(result: ArtifactSaveResult) {
            val expected = fixture.checklist.id to result
            // Deliver the network result before asking Compose to synchronize the UI.
            waitMainIdle { model.saveResult.value == expected }
        }
        val saved = ByteArrayOutputStream()
        saveChecklist(fixture) { saved }
        awaitSaveResult(ArtifactSaveResult.Saved)
        assertDisplayed("File saved")
        saved.assertChecklistSaved(fixture)
        fixture.downloadGranted = false
        saveChecklist(fixture) { error("Denied save opened the destination") }
        awaitSaveResult(ArtifactSaveResult.Denied)
        assertDisplayedWithout("Download access is unavailable.", "Save file")
        assertEquals(2, fixture.requestedDownloads.size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun reopeningTheOriginalArtifactWhileSavingDoesNotRepeatTheOldConfirmation() {
        val finishDownload = CountDownLatch(1)
        val fixture =
            ArtifactApiFixture(app.fixture, summaryDownloadAllowed = true).apply {
                beforeDownload = { finishDownload.await() }
            }
        installAndOpen(HUB, fixture, clickItem = { it.checklist.title })
        awaitFileAction("Save file")
        val saved = ByteArrayOutputStream()
        val model = artifactModel
        releaseLatches(finishDownload) {
            saveChecklist(fixture) { saved }
            waitMainIdle { fixture.requestedDownloads.isNotEmpty() }
            text(fixture.summary.title).performClick()
            checkSaveFileAction(enabled = false, close = true)
            finishDownload.signalAndAwait { waitMainIdle { model.saveResult.value == null } }
            assertMissing("File saved")
            text(fixture.checklist.title).performClick()
            fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
            checkSaveFileAction(enabled = true)
        }
        saved.assertChecklistSaved(fixture)
        assertMissing("File saved")
    }

    @Test
    fun saveRetriesTheGrantButDoesNotReplayADestinationWrite() {
        val grantAttempts = AtomicInteger()
        val fixture = installAndOpen(HUB, clickItem = { it.checklist.title })
        interceptPath("/api/artifact-references/checklist1.md/download") { req, respond ->
            if (grantAttempts.incrementAndGet() <= 2) httpStatusResponse(503, "0") else respond(req)
        }
        awaitFileAction("Save file")
        closeArtifactActions()
        val saved = ByteArrayOutputStream()
        val destinationAttempts = AtomicInteger()
        saveChecklist(fixture) {
            destinationAttempts.incrementAndGet()
            saved
        }
        awaitText("File saved")
        assertEquals(3, grantAttempts.get())
        assertEquals(1, destinationAttempts.get())
        saved.assertChecklistSaved(fixture)
        saveChecklist(fixture) {
            destinationAttempts.incrementAndGet()
            throw IOException("Document provider failed after being invoked")
        }
        awaitText("Couldn’t save the file.")
        checkSaveFileAction(enabled = true)
        assertEquals(4, grantAttempts.get())
        assertEquals(2, destinationAttempts.get())
    }

    @Test
    fun chatResourcesPagesItsOwnCatalogAndReturnsThroughTheSharedPreview() {
        val firstPage = CountDownLatch(1)
        val fixture = installFixture {
            pageSize = 2
            beforeCatalog = { firstPage.await() }
        }
        app.responseGate.countDown()
        releaseLatches(firstPage) {
            clickAfter(fixture.sourceTitle)
            assertTrue(fixture.catalogScopes.isEmpty())
            openChatAction("Chat resources")
            tag("chat_artifact_resources").assertIsDisplayed()
            text(fixture.checklist.title).assertDoesNotExist()
        }
        awaitText(fixture.slides.title)
        assertTrue(fixture.catalogScopes.contains(CHAT_PERSONAL to null))
        assertTrue(fixture.catalogScopes.contains(CHAT_PERSONAL to "2"))
        assertTrue(fixture.catalogScopes.all { it.first == CHAT_PERSONAL })
        text(fixture.image.title).assertDoesNotExist()
        val row = text(fixture.summary.title).assertHeightIsAtLeast(72.dp)
        val title = unmergedText(fixture.summary.title)
        title.assertCatalogTypography(17.sp, FontWeight.Normal)
        assertEquals(72.dp, title.bounds().left - row.bounds().left)
        row.clickAndExpect { awaitPreview(fixture.summary.title) }
        assertMissing("Save file")
        desc("Back to chat resources").performClick()
        tag("chat_artifact_resources").assertIsDisplayed()
        awaitText(fixture.slides.title)
        clickBackAndExpect { tag("conversation").assertIsDisplayed() }
        val previousPageRequests = fixture.catalogScopes.size
        val reopened = CountDownLatch(1)
        fixture.beforeCatalog = { reopened.await() }
        releaseLatches(reopened) {
            openChatAction("Chat resources")
            text(fixture.slides.title).assertIsDisplayed()
        }
        waitMainIdle { fixture.catalogScopes.size > previousPageRequests }
        text(fixture.slides.title).assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    fun conversationCardOpensAnAuthorizedPreviewWithoutReadingTheCatalog() {
        val fixture =
            ArtifactApiFixture(app.fixture, imageDownloadAllowed = true).apply {
                install()
                installInlineHistory()
                app.fixture.historyReply +=
                    "\n\n[${checklist.title}](/artifacts/checklist1.md) [${image.title}](/artifacts/thumbnail1.png)"
            }
        startChat(fixture, fixture.checklist.title)
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        val summary = node(hasText(fixture.summary.title) and button)
        val checklist = node(hasText(fixture.checklist.title) and button)
        val picture = hasContentDescription("Preview ${fixture.image.title}") and button
        val image = node(picture)
        val intro = text("The release summary is ready.")
        val summaryBounds = summary.assertHeightIsAtLeast(60.dp).bounds()
        val checklistBounds = checklist.bounds()
        assertEquals(12.dp, summaryBounds.top - intro.bounds().bottom)
        assertEquals(8.dp, checklistBounds.top - summaryBounds.bottom)
        assertEquals(8.dp, image.bounds().top - checklistBounds.bottom)
        // A card reads its own reference for its size and picture, never the catalog.
        assertTrue(fixture.catalogScopes.isEmpty())
        summary.focus().assertIsFocused().press(Key.Enter)
        awaitPreview("summary.md")
        assertDisplayedWithout(tag("artifact_preview"), text("Save file"))
        assertTrue("/api/artifact-references/artifacts2.md" in fixture.requestedReferences)
        assertTrue(fixture.catalogScopes.isEmpty())
        clickBackAndExpect { waitExists(picture) }
        summary.assertIsFocused()
        image.clickAndExpect { waitTag("artifact_image_toolbar") }
        clickBackAndExpect { waitExists(picture and isFocused()) }
        assertTrue(fixture.catalogScopes.isEmpty())
    }

    @Test
    fun adjacentArtifactCardsUseEightDpThroughMarkdownListsAndEarlierReplies() {
        val note = "Additional material for the handoff."
        val handoff = "Release handoff notes"
        val fixture = installFixture { installInlineHistory() }
        val latest =
            app.fixture.historyReply +
                "\n\n- [${fixture.checklist.title}](/artifacts/checklist1.md)" +
                "\n- [${fixture.image.title}](/artifacts/thumbnail1.png)" +
                "\n- $note\n- [$handoff](/artifacts/part000001.md)"
        val earlier =
            "[${fixture.site.title}](https://fixture.okou.app/)\n\n[${fixture.slides.title}](/artifacts/launchdeck.pptx)"
        val promptPayload =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Review the release files"}]}}"""
        fun out(id: String, seq: Long, text: String) = replyEventWire(id, seq, text)
        app.fixture.setChatHistory(
            promptPayloadWire("input", 17, promptPayload),
            out("earlier-output", 19, earlier),
            out("output", 23, latest),
            completedEventWire(),
        )
        startChat(fixture, fixture.slides.title)
        val latestItems =
            listOf(
                text(fixture.summary.title),
                text(fixture.checklist.title),
                desc("Preview ${fixture.image.title}"),
                text(note),
                text(handoff),
                tag("remaining-artifacts-rail"),
            )
        assertEquals(
            listOf(8.dp, 8.dp, 12.dp, 12.dp, 8.dp),
            latestItems
                .map { it.bounds() }
                .zipWithNext { above, below -> below.top - above.bottom },
        )
        val site = text(fixture.site.title).bounds()
        val slides = text(fixture.slides.title).bounds()
        assertEquals(site.top, slides.top)
        assertEquals(8.dp, slides.left - site.right)
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun inlineArtifactPreviewReturnsToTheFindHit() {
        val fixture = installFixture { installInlineHistory() }
        startChat(fixture, fixture.summary.title)
        openChatAction("Find messages")
        val query = tag("conversation_find_query")
        query.replaceTextAndExpect("artifacts2.md") { awaitText("No matching messages") }
        query.replaceTextAndExpect("launch summary") { waitExists(hasFindMatchCount(1)) }
        val cardLabel = hasText(fixture.summary.title) and hasClickAction()
        node(cardLabel).performClick()
        waitAny(hasTestTag("conversation_find_hit") and isFocused())
        val card = node(cardLabel)
        card.assertIsDisplayed().clickAndExpect { awaitPreview("summary.md") }
        assertDisplayedWithout(tag("chat_list"), tag("conversation"))
        compose.pressBackAndExpect { waitAny(cardLabel and isFocused()) }
        card.assertDisplayedAndFocused()
        clickBackAndExpect { query.assertTextContains("launch summary") }
        waitExists(hasFindMatchCount(1))
        assertTrue(fixture.catalogScopes.isEmpty())
    }

    @Test
    @KeyboardInput
    fun chatResourcesReturnsToTheReadingPositionAndFindQuery() {
        val target = "Find the launch checklist"
        val earlier = "Earlier reading marker 4"
        val fixture = installFixture()
        val history = app.fixture
        history.historyCatchUp = { emptyCatchUpResponse() }
        history.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            val after = url.queryParameter("sinceSeqId")?.toLong() ?: 0
            val rows =
                (1L..20L)
                    .filter { it > after }
                    .joinToString(",") { seq ->
                        val id =
                            if (seq == 20L) HISTORY_LAST_EVENT
                            else "aaaaaaaa-aaaa-4aaa-8aaa-${seq.toString().padStart(12, '0')}"
                        val body = if (seq == 20L) target else "Earlier reading marker $seq"
                        replyEventWire(id, seq, body, thread = url.pathSegments[2], run = null)
                    }
            historyRowsResponse(rows, lastSeqId = 20)
        }
        startChat(fixture, target)
        val actions = desc("Chat actions")
        actions.performClick()
        val find = text("Find messages")
        val resources = text("Chat resources")
        assertTrue(find.bounds().top < resources.bounds().top)
        find.performClick()
        val query = tag("conversation_find_query")
        query.replaceTextAndExpect("launch checklist") { waitExists(hasFindMatchCount(1)) }
        text(target).performClick()
        val focusedHit = hasTestTag("conversation_find_hit") and isFocused()
        waitAny(focusedHit)
        tag("conversation").performScrollToNode(hasText(earlier))
        val marker = text(earlier)
        val readingTop = marker.displayedBounds().top
        val jump = hasTestTag("conversation_jump")
        waitAny(jump)
        clickThrough(actions, resources)
        tag("chat_artifact_resources").assertIsDisplayed()
        compose.pressBackAndExpect { tag("chat_artifact_resources").assertDoesNotExist() }
        waitAny(jump or focusedHit)
        assertEquals(readingTop, marker.displayedBounds().top)
        clickBackAndExpect { query.assertTextContains("launch checklist") }
        waitExists(hasFindMatchCount(1))
    }

    @Test
    fun workspaceCatalogHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = installAndOpen(HUB)
        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to artifacts")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }

    @Test
    fun chatResourcesHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = installAndOpen(RESOURCES)
        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to chat resources")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }
}
