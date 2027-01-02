package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
internal class ReplyResultCardsTest : ArtifactPreviewFixture() {
    private var opened: Pair<String, String>? = null
    private val actions =
        ChatArtifactActions(
            open = { link, key -> opened = link to key },
            restoreKey = null,
            restored = {},
            threadId = TEST_CHAT_PERSONAL,
        )

    private fun card(ref: String, title: String) =
        checkNotNull(parseMessageArtifact("/artifacts/$ref")).replyArtifact(title)

    @Test
    fun clippedCardInOriginalLayoutStartsReferenceLookupBeforePause(): Unit =
        ArtifactsTestApi().use { api ->
            val ref = "aaaaaaaaaa"
            api.installFiles {
                file("report", "quarterly.pdf", byteArrayOf(), ref, contentType = "application/pdf")
            }
            withFixtureScope(Dispatchers.Main.immediate) { scope ->
                val images = InlineArtifactImages(api.artifacts, scope, ::artifactProblem)
                val reader = actions.copy(images = images)
                val result = card(ref, ref)
                setThemedContent {
                    ScopedEntryLifecycleOwner(Lifecycle.State.RESUMED) {
                        Column(Modifier.height(160.dp).verticalScroll(rememberScrollState())) {
                            Spacer(Modifier.height(200.dp))
                            RemainingReplyArtifacts(listOf(result), "turn", reader)
                        }
                    }
                }
                compose.waitUntilExactlyOneExists(hasText("quarterly.pdf"), 5_000)
                text("quarterly.pdf").assertIsNotDisplayed()
                api.server.requireRequest("GET", "/api/artifact-references/$ref")
            }
        }

    @Test
    fun singleResultKeepsItsFrameAndDropsPrivateMetadataWhilePaused(): Unit =
        ArtifactsTestApi().use { api ->
            val ref = "aaaaaaaaaa"
            val files = api.installFiles {
                file("report", "quarterly.pdf", byteArrayOf(), ref, contentType = "application/pdf")
            }
            val gate = LatchGate()
            api.commandResponse = { request ->
                gate.hold(10)
                files.resolve(request)
            }
            withFixtureScope(Dispatchers.Main.immediate) { scope ->
                val images = InlineArtifactImages(api.artifacts, scope, ::artifactProblem)
                // The gate keeps a started read alive even before the server counts its request.
                val reads = scope.coroutineContext.job
                val reader = actions.copy(images = images)
                val bare = card(ref, ref)
                var result by mutableStateOf(bare)
                var lifecycle by mutableStateOf(Lifecycle.State.RESUMED)
                releaseLatches(gate.release) {
                    setThemedContent {
                        ScopedEntryLifecycleOwner(lifecycle) {
                            Column(Modifier.height(160.dp).verticalScroll(rememberScrollState())) {
                                // onVisibilityChanged uses the window, even when the column clips.
                                val windowHeight = LocalWindowInfo.current.containerDpSize.height
                                Spacer(Modifier.height(windowHeight))
                                RemainingReplyArtifacts(listOf(result), "turn", reader)
                            }
                        }
                    }
                    text(ref).assertIsNotDisplayed()
                    assertTrue("Read started outside the window", reads.children.none())
                    updateAndSettle { lifecycle = Lifecycle.State.STARTED }
                    text(ref).performScrollTo().assertIsDisplayed()
                    assertTrue("Read started while paused", reads.children.none())
                    assertEquals(0, api.server.requestCount)
                    val height = text(ref).getUnclippedBoundsInRoot().height

                    updateAndSettle { lifecycle = Lifecycle.State.RESUMED }
                    compose.waitUntil(5_000) { gate.started.count == 0L }
                    api.server.requireRequest("GET", "/api/artifact-references/$ref")
                    text(ref).performClick()
                    assertEquals(bare.link to bare.turnFocusKey("turn"), opened)
                    gate.release.countDown()
                    compose.awaitText("quarterly.pdf")
                    text("quarterly.pdf").assertHeightIsEqualTo(height)
                    updateAndSettle { result = bare.copy(title = "Quarterly report") }
                    text("Quarterly report").assertIsDisplayed()

                    updateAndSettle { lifecycle = Lifecycle.State.STARTED }
                    updateAndSettle { images.revoke(bare.link, ArtifactProblem.Denied) }
                    text("Quarterly report").assertIsDisplayed()
                    text("File · No access").assertIsDisplayed()
                    updateAndSettle { result = bare }
                    val restored = text(ref).assertHeightIsEqualTo(height).fetchSemanticsNode()
                    assertEquals("Preview $ref", restored.config[SemanticsActions.OnClick].label)
                }
            }
        }

    @Test
    @Config(qualifiers = "de-rDE-w320dp-h700dp-xhdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun failedPreviewsKeepTheTranslatedStatusAboveTheImageCount(): Unit =
        ArtifactsTestApi().use { api ->
            withFixtureScope(Dispatchers.Main.immediate) { scope ->
                val pictures =
                    listOf(card("aaaaaaaaaa.png", "Lake"), card("bbbbbbbbbb.jpg", "Train"))
                var reader by mutableStateOf(actions)
                setThemedContent { RemainingReplyArtifacts(pictures, "turn", reader) }
                val stack = compose.onNodeWithContentDescription("2 Bilder")
                val bounds = stack.getUnclippedBoundsInRoot()
                updateAndSettle {
                    val images = InlineArtifactImages(api.artifacts, scope, ::artifactProblem)
                    pictures.forEach { images.revoke(checkNotNull(inlineImageSource(it.link))) }
                    reader = actions.copy(images = images)
                }
                assertEquals(bounds, stack.getUnclippedBoundsInRoot())
                val count = compose.onNodeWithText("2", useUnmergedTree = true)
                val label =
                    compose
                        .onAllNodesWithText("Vorschau nicht verfügbar", useUnmergedTree = true)
                        .onLast()
                val layouts = mutableListOf<TextLayoutResult>()
                label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    assertTrue(it(layouts))
                }
                assertFalse(layouts.single().hasVisualOverflow)
                assertTrue(
                    label.getUnclippedBoundsInRoot().bottom < count.getUnclippedBoundsInRoot().top,
                )
                stack.performClick()
                assertEquals(pictures.first().link to pictures.first().turnFocusKey("turn"), opened)
            }
        }

    @Test
    fun imageStackOpensTheFirstPictureAndAcceptsKeyboardReturnFromTheSecond() =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            val first = card("aaaaaaaaaa.png", "Lake")
            val second = card("bbbbbbbbbb.jpg", "Train")
            var restoreKey by mutableStateOf<String?>(null)
            setThemedContent {
                FocusReturnTestContent(InputMode.Keyboard) {
                    RemainingReplyArtifacts(
                        listOf(first, second),
                        "turn",
                        actions.copy(restoreKey = restoreKey, restored = { restoreKey = null }),
                    )
                }
            }
            val stack = compose.onNodeWithContentDescription("2 images")
            stack.assertIsDisplayed().performClick()
            assertEquals(first.link to first.turnFocusKey("turn"), opened)
            updateAndSettle { restoreKey = second.turnFocusKey("turn") }
            stack.assertIsFocused()
            assertNull(restoreKey)
        }

    @Test
    fun mixedResultsRestoreTheFullSheetAndOpenTheSelectedFragment() {
        val picture = card("aaaaaaaaaa.png", "Lake")
        val report = card("bbbbbbbbbb.pdf#page=2", "Appendix")
        val gallery =
            actions.copy(
                open = { _, _ -> error("Expected a reply gallery") },
                openInlineImage = actions.open,
            )
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            OkouTheme { RemainingReplyArtifacts(listOf(picture, report), "turn", gallery) }
        }
        text("Deliverables (2)").assertIsDisplayed()
        text("Lake").assertWidthIsEqualTo(220.dp).performClick()
        assertEquals(picture.link to picture.turnFocusKey("turn"), opened)
        text("View all").performClick()
        val sheet = "remaining-artifacts-sheet"
        compose.awaitTag(sheet)
        restoration.emulateSavedInstanceStateRestore()
        compose.awaitTag(sheet)
        val inSheet = hasAnyAncestor(hasTestTag(sheet))
        compose.onNode(inSheet and hasText("Lake")).assertIsDisplayed()
        compose.onNode(inSheet and hasText("Appendix")).performClick()
        assertEquals(report.link to report.turnFocusKey("turn"), opened)
        tag(sheet).assertDoesNotExist()
    }
}
