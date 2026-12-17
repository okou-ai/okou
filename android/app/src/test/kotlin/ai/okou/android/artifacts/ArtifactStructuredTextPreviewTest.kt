package ai.okou.android.artifacts

import ai.okou.android.ChatListApiFixture
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.down
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.moveBy
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.up
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h840dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtifactStructuredTextPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun csvTableRendersScrollsKeepsCopyActionFixedAndCopiesTsv() {
        val raw =
            "ID,Owner,Status,Region,Notes\n" +
                "1,Ada,\"Ship\nsoon\",North,\"Update the release notes before publishing\"\n" +
                "2,Bob,Draft,South,Ready"
        val structured = checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Csv, raw))
        showPreview(title = "metrics.csv", text = raw, structured = structured)

        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()
        compose.onNodeWithText("CSV").assertIsDisplayed()
        compose.onNodeWithText("ID").assertIsDisplayed()
        compose.onNodeWithText("Ada").assertIsDisplayed()

        val copy =
            compose.onNodeWithContentDescription(
                compose.activity.getString(R.string.conversation_table_copy),
            )
        val initialCopyBounds = copy.getUnclippedBoundsInRoot()
        val grid = compose.onNodeWithTag("artifact_csv_table_grid")
        fun range() =
            grid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(range().maxValue() > 0f)
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(400f, 0f)) }
        compose.waitUntil(5_000) { range().value() > 0f }
        compose.onNodeWithText("Ready").assertIsDisplayed()
        assertEquals(initialCopyBounds, copy.getUnclippedBoundsInRoot())

        copy.performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(
            "ID\tOwner\tStatus\tRegion\tNotes\n" +
                "1\tAda\tShip soon\tNorth\tUpdate the release notes before publishing\n" +
                "2\tBob\tDraft\tSouth\tReady",
            clipboard(),
        )
    }

    @Test
    @Config(sdk = [32])
    fun csvAndJsonCopyReportFeedbackNoticesBeforeAndroid13() {
        val notices = mutableListOf<CopyFeedbackNotice>()
        val csvRaw = "k,v\na,1"
        val csvStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Csv, csvRaw))
        val jsonRaw = """{"ok":true}"""
        val jsonStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Json, jsonRaw))
        compose.setContent {
            OkouTheme(dark = false) {
                Column {
                    ArtifactTextPreviewBody(
                        text = csvRaw,
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        structured = csvStructured,
                        onCopyFeedback = { notices.add(it) },
                    )
                    ArtifactTextPreviewBody(
                        text = jsonRaw,
                        markdown = null,
                        interactiveActive = true,
                        documentActions = null,
                        structured = jsonStructured,
                        onCopyFeedback = { notices.add(it) },
                    )
                }
            }
        }
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.conversation_table_copy),
            )
            .performClick()
        compose.waitUntil(5_000) { notices.size == 1 }
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.conversation_code_copy),
            )
            .performClick()
        compose.waitUntil(5_000) { notices.size == 2 }
        assertEquals(
            listOf(
                CopyFeedbackNotice(R.string.conversation_table_copied),
                CopyFeedbackNotice(R.string.conversation_code_copied),
            ),
            notices,
        )
    }

    @Test
    fun tsvTableRendersLabelAndCopiesNormalizedTsv() {
        val raw = "team\tscore\nandroid\t99"
        val structured = checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Tsv, raw))
        showPreview(title = "scores.tsv", text = raw, structured = structured)

        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()
        compose.onNodeWithText("TSV").assertIsDisplayed()
        compose.onNodeWithText("android").assertIsDisplayed()
        compose.onNodeWithText("99").assertIsDisplayed()
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.conversation_table_copy),
            )
            .performClick()
        compose.waitUntil(5_000) { clipboard() == "team\tscore\nandroid\t99" }
    }

    @Test
    fun jsonCardFormatsHighlightsOffThreadAndCopiesFormattedJson() {
        val raw = """{"status":"ok","delta":-1.5e-3,"active":true,"items":[1,2]}"""
        val structured =
            checkNotNull(
                parseArtifactStructuredText(ArtifactDocumentFormat.Json, raw)
                    as? ArtifactStructuredText.FormattedJson,
            )
        showPreview(title = "payload.json", text = raw, structured = structured)

        compose.onNodeWithTag("artifact_json_preview").assertIsDisplayed()
        compose.onNodeWithText("JSON").assertIsDisplayed()
        val sourceText = compose.onNodeWithText("\"status\": \"ok\"", substring = true)
        sourceText.assertIsDisplayed()

        // Verify off-thread syntax highlighting populates distinct spans on the rendered text.
        compose.waitUntil(5_000) {
            val layouts = mutableListOf<TextLayoutResult>()
            sourceText.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val spans = layouts.singleOrNull()?.layoutInput?.text?.spanStyles.orEmpty()
            spans.map { it.item.color }.distinct().size >= 3
        }

        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.conversation_code_copy),
            )
            .performClick()
        compose.waitUntil(5_000) { clipboard() == structured.formatted }
    }

    @Test
    fun jsonCardReplacesDisplayedTextImmediatelyWhenDocumentUpdatesInPlace() {
        val firstRaw = """{"version":1,"name":"first"}"""
        val secondRaw = """{"version":2,"name":"second"}"""
        val first =
            checkNotNull(
                parseArtifactStructuredText(ArtifactDocumentFormat.Json, firstRaw)
                    as? ArtifactStructuredText.FormattedJson,
            )
        val second =
            checkNotNull(
                parseArtifactStructuredText(ArtifactDocumentFormat.Json, secondRaw)
                    as? ArtifactStructuredText.FormattedJson,
            )
        val activeStructured = mutableStateOf<ArtifactStructuredText>(first)
        compose.setContent {
            OkouTheme(dark = false) {
                ArtifactTextPreviewBody(
                    text = firstRaw,
                    markdown = null,
                    interactiveActive = true,
                    documentActions = null,
                    structured = activeStructured.value,
                )
            }
        }
        compose.onNodeWithText("\"name\": \"first\"", substring = true).assertIsDisplayed()
        compose.runOnIdle { activeStructured.value = second }
        compose.onNodeWithText("\"name\": \"second\"", substring = true).assertIsDisplayed()
        compose.onNodeWithText("\"name\": \"first\"", substring = true).assertDoesNotExist()
        val updatedNode = compose.onNodeWithText("\"name\": \"second\"", substring = true)
        compose.waitUntil(5_000) {
            val layouts = mutableListOf<TextLayoutResult>()
            updatedNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val spans = layouts.singleOrNull()?.layoutInput?.text?.spanStyles.orEmpty()
            spans.map { it.item.color }.distinct().size >= 3
        }
    }

    @Test
    fun malformedStructuredDocumentsFallBackToRawSelectableText() {
        val brokenJson = """{"unclosed": [1, 2,"""
        assertNull(parseArtifactStructuredText(ArtifactDocumentFormat.Json, brokenJson))
        showPreview(title = "broken.json", text = brokenJson, structured = null)
        compose.onNodeWithText(brokenJson).assertIsDisplayed()
        compose.onNodeWithTag("artifact_json_preview").assertDoesNotExist()
        compose.onNodeWithTag("artifact_csv_table").assertDoesNotExist()
    }

    @Test
    fun overflowingCsvAndJsonHandOffEdgeDragsAndContainMidDragsInsidePager() {
        val wideCsv =
            "Col1,Col2,Col3,Col4,Col5,Col6\n" +
                "AlphaValue,BetaValue,GammaValue,DeltaValue,EpsilonValue,ZetaValue"
        val wideJson = """{"longKey":"${"very_long_segment_".repeat(12)}"}"""
        val csvStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Csv, wideCsv))
        val jsonStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Json, wideJson))

        var currentPage = 1
        compose.setContent {
            OkouTheme(dark = false) {
                val pagerState = rememberPagerState(initialPage = 1, pageCount = { 3 })
                currentPage = pagerState.currentPage
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize().testTag("test_pager"),
                ) { page ->
                    when (page) {
                        0 -> Text("Previous page")
                        1 ->
                            ArtifactPreview(
                                source =
                                    ViewerMediaSource.Artifact(
                                        ArtifactPreviewState(
                                            "csv-wide",
                                            ArtifactItem(
                                                "csv-wide",
                                                "wide.csv",
                                                ArtifactKind.File,
                                                null,
                                            ),
                                            content =
                                                ArtifactContent.Text(
                                                    wideCsv,
                                                    structured = csvStructured,
                                                ),
                                        ),
                                        model = null,
                                    ),
                                position = rememberScrollState(),
                                wide = false,
                                sourceChat = null,
                                restoreSourceFocus = false,
                                onSourceFocusRestored = {},
                                onSource = {},
                                chrome = ViewerPageChrome(),
                                onBrowserLaunchFailure = null,
                                active = pagerState.currentPage == 1,
                            )
                        else ->
                            ArtifactPreview(
                                source =
                                    ViewerMediaSource.Artifact(
                                        ArtifactPreviewState(
                                            "json-wide",
                                            ArtifactItem(
                                                "json-wide",
                                                "wide.json",
                                                ArtifactKind.File,
                                                null,
                                            ),
                                            content =
                                                ArtifactContent.Text(
                                                    wideJson,
                                                    structured = jsonStructured,
                                                ),
                                        ),
                                        model = null,
                                    ),
                                position = rememberScrollState(),
                                wide = false,
                                sourceChat = null,
                                restoreSourceFocus = false,
                                onSourceFocusRestored = {},
                                onSource = {},
                                chrome = ViewerPageChrome(),
                                onBrowserLaunchFailure = null,
                                active = pagerState.currentPage == 2,
                            )
                    }
                }
            }
        }

        // Page 1 (wide CSV): inward drags and mid-drag/fling hits at the edge stay on Page 1.
        val csvGrid = compose.onNodeWithTag("artifact_csv_table_grid")
        fun csvRange() =
            csvGrid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(csvRange().maxValue() > 0f)
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertTrue(csvRange().value() > 0f)

        // Dragging/flinging across the right edge in one gesture does not turn the page.
        val csvNearEndDelta = (csvRange().maxValue() - 20f) - csvRange().value()
        csvGrid.performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(csvNearEndDelta, 0f))
        }
        compose.waitForIdle()
        csvGrid.performTouchInput { swipeLeft(durationMillis = 120) }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertEquals(csvRange().maxValue(), csvRange().value(), 1f)

        // Starting inward from the right edge and reversing past the edge stays on Page 1.
        csvGrid.performTouchInput {
            down(center)
            moveBy(Offset(80f, 0f))
            moveBy(Offset(-220f, 0f))
            up()
        }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertEquals(csvRange().maxValue(), csvRange().value(), 1f)

        // A fresh swipe started at the right edge hands off cleanly to Page 2 (wide JSON).
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { currentPage == 2 }

        // Page 2 (wide JSON): inward drag and fling across the left edge stay on Page 2.
        val jsonSource = compose.onNodeWithTag("artifact_json_source")
        fun jsonRange() =
            jsonSource.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(jsonRange().maxValue() > 0f)
        jsonSource.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(2, currentPage)
        assertTrue(jsonRange().value() > 0f)

        val jsonNearStartDelta = 20f - jsonRange().value()
        jsonSource.performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(jsonNearStartDelta, 0f))
        }
        compose.waitForIdle()
        jsonSource.performTouchInput { swipeRight(durationMillis = 120) }
        compose.waitForIdle()
        assertEquals(2, currentPage)
        assertEquals(0f, jsonRange().value(), 1f)

        // A fresh swipe started at the left edge hands off back to Page 1 (wide CSV).
        jsonSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 1 }

        // Scroll CSV back to the left edge, then a fresh swipe right hands off to Page 0.
        csvGrid.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(-20_000f, 0f)) }
        compose.waitForIdle()
        assertEquals(0f, csvRange().value(), 1f)
        csvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 0 }
    }

    @Test
    fun nonOverflowingAndRtlStructuredPreviewsHandOffToPager() {
        val narrowCsv = "A,B\n1,2"
        val wideCsv =
            "Col1,Col2,Col3,Col4,Col5,Col6\n" +
                "AlphaValue,BetaValue,GammaValue,DeltaValue,EpsilonValue,ZetaValue"
        val wideJson = """{"longKey":"${"very_long_segment_".repeat(12)}"}"""
        val narrowCsvStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Csv, narrowCsv))
        val wideCsvStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Csv, wideCsv))
        val wideJsonStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Json, wideJson))

        var currentPage = 1
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = false) {
                    val pagerState = rememberPagerState(initialPage = 1, pageCount = { 4 })
                    currentPage = pagerState.currentPage
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize().testTag("rtl_test_pager"),
                    ) { page ->
                        when (page) {
                            0 ->
                                ArtifactPreview(
                                    source =
                                        ViewerMediaSource.Artifact(
                                            ArtifactPreviewState(
                                                "csv-narrow",
                                                ArtifactItem(
                                                    "csv-narrow",
                                                    "narrow.csv",
                                                    ArtifactKind.File,
                                                    null,
                                                ),
                                                content =
                                                    ArtifactContent.Text(
                                                        narrowCsv,
                                                        structured = narrowCsvStructured,
                                                    ),
                                            ),
                                            model = null,
                                        ),
                                    position = rememberScrollState(),
                                    wide = false,
                                    sourceChat = null,
                                    restoreSourceFocus = false,
                                    onSourceFocusRestored = {},
                                    onSource = {},
                                    chrome = ViewerPageChrome(),
                                    onBrowserLaunchFailure = null,
                                    active = pagerState.currentPage == 0,
                                    modifier = Modifier.testTag("rtl_page_0"),
                                )
                            1 ->
                                ArtifactPreview(
                                    source =
                                        ViewerMediaSource.Artifact(
                                            ArtifactPreviewState(
                                                "csv-rtl-wide",
                                                ArtifactItem(
                                                    "csv-rtl-wide",
                                                    "wide-rtl.csv",
                                                    ArtifactKind.File,
                                                    null,
                                                ),
                                                content =
                                                    ArtifactContent.Text(
                                                        wideCsv,
                                                        structured = wideCsvStructured,
                                                    ),
                                            ),
                                            model = null,
                                        ),
                                    position = rememberScrollState(),
                                    wide = false,
                                    sourceChat = null,
                                    restoreSourceFocus = false,
                                    onSourceFocusRestored = {},
                                    onSource = {},
                                    chrome = ViewerPageChrome(),
                                    onBrowserLaunchFailure = null,
                                    active = pagerState.currentPage == 1,
                                    modifier = Modifier.testTag("rtl_page_1"),
                                )
                            2 ->
                                ArtifactPreview(
                                    source =
                                        ViewerMediaSource.Artifact(
                                            ArtifactPreviewState(
                                                "json-rtl-wide",
                                                ArtifactItem(
                                                    "json-rtl-wide",
                                                    "wide-rtl.json",
                                                    ArtifactKind.File,
                                                    null,
                                                ),
                                                content =
                                                    ArtifactContent.Text(
                                                        wideJson,
                                                        structured = wideJsonStructured,
                                                    ),
                                            ),
                                            model = null,
                                        ),
                                    position = rememberScrollState(),
                                    wide = false,
                                    sourceChat = null,
                                    restoreSourceFocus = false,
                                    onSourceFocusRestored = {},
                                    onSource = {},
                                    chrome = ViewerPageChrome(),
                                    onBrowserLaunchFailure = null,
                                    active = pagerState.currentPage == 2,
                                    modifier = Modifier.testTag("rtl_page_2"),
                                )
                            else -> Text("Last RTL page")
                        }
                    }
                }
            }
        }

        // Page 1 (native RTL wide CSV): swipeRight scrolls inward; fresh swipeLeft at 0 goes to 0.
        val narrowCsvGrid =
            compose.onNode(
                hasTestTag("artifact_csv_table_grid") and hasAnyAncestor(hasTestTag("rtl_page_0")),
            )
        val csvGrid =
            compose.onNode(
                hasTestTag("artifact_csv_table_grid") and hasAnyAncestor(hasTestTag("rtl_page_1")),
            )
        fun csvRange() =
            csvGrid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(csvRange().maxValue() > 0f)
        csvGrid.performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { currentPage == 0 }

        // Page 0 (non-overflowing CSV): swipeRight turns back to Page 1.
        narrowCsvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 1 }

        // Scroll RTL CSV to its far end, then fresh swipeRight hands off to Page 2 (LTR JSON).
        csvGrid.performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(1, currentPage)
        assertTrue(csvRange().value() > 0f)
        csvGrid.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(20_000f, 0f)) }
        compose.waitForIdle()
        assertEquals(csvRange().maxValue(), csvRange().value(), 1f)
        csvGrid.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 2 }

        // Page 2 (LTR-forced JSON inside RTL pager): swipeLeft scrolls inward, fresh swipeRight at
        // value == 0 hands off to Page 3 (next page in RTL).
        val jsonSource =
            compose.onNode(
                hasTestTag("artifact_json_source") and hasAnyAncestor(hasTestTag("rtl_page_2")),
            )
        fun jsonRange() =
            jsonSource.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(jsonRange().maxValue() > 0f)
        jsonSource.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(2, currentPage)
        assertTrue(jsonRange().value() > 0f)
        jsonSource.performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(-20_000f, 0f))
        }
        compose.waitForIdle()
        assertEquals(0f, jsonRange().value(), 1f)
        jsonSource.performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { currentPage == 3 }
    }

    @Test
    fun passiveStructuredPreviewHidesCopyActions() {
        val raw = "a,b\n1,2"
        val structured = checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Csv, raw))
        showPreview(title = "passive.csv", text = raw, structured = structured, active = false)

        compose.onNodeWithTag("artifact_csv_table").assertIsDisplayed()
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(R.string.conversation_table_copy),
            )
            .assertDoesNotExist()
    }

    @Test
    @Config(fontScale = 2f)
    fun rtlDarkLargeFontScaleKeepsCsvRtlAndJsonSourceLtr() {
        val csvRaw = "رقم,اسم\n1,علي"
        val csvStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Csv, csvRaw))
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = true) {
                    ArtifactPreview(
                        source =
                            ViewerMediaSource.Artifact(
                                ArtifactPreviewState(
                                    "rtl-csv",
                                    ArtifactItem("rtl-csv", "rtl.csv", ArtifactKind.File, null),
                                    content =
                                        ArtifactContent.Text(csvRaw, structured = csvStructured),
                                ),
                                model = null,
                            ),
                        position = rememberScrollState(),
                        wide = false,
                        sourceChat = null,
                        restoreSourceFocus = false,
                        onSourceFocusRestored = {},
                        onSource = {},
                        chrome = ViewerPageChrome(),
                        onBrowserLaunchFailure = null,
                    )
                }
            }
        }
        val first = compose.onNodeWithText("رقم").assertIsDisplayed().getUnclippedBoundsInRoot()
        val second = compose.onNodeWithText("اسم").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Expected RTL column order: first=$first second=$second",
            first.left >= second.right,
        )
    }

    @Test
    @Config(fontScale = 2f)
    fun rtlDarkLargeFontScaleKeepsJsonSourceLtrWhileHeaderFollowsRtl() {
        val jsonRaw = """{"k":1}"""
        val jsonStructured =
            checkNotNull(parseArtifactStructuredText(ArtifactDocumentFormat.Json, jsonRaw))
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme(dark = true) {
                    ArtifactPreview(
                        source =
                            ViewerMediaSource.Artifact(
                                ArtifactPreviewState(
                                    "rtl-json",
                                    ArtifactItem("rtl-json", "rtl.json", ArtifactKind.File, null),
                                    content =
                                        ArtifactContent.Text(jsonRaw, structured = jsonStructured),
                                ),
                                model = null,
                            ),
                        position = rememberScrollState(),
                        wide = false,
                        sourceChat = null,
                        restoreSourceFocus = false,
                        onSourceFocusRestored = {},
                        onSource = {},
                        chrome = ViewerPageChrome(),
                        onBrowserLaunchFailure = null,
                    )
                }
            }
        }
        val label = compose.onNodeWithText("JSON").assertIsDisplayed().getUnclippedBoundsInRoot()
        val copy =
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.conversation_code_copy),
                )
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue("Expected RTL header with label right of copy button", label.left >= copy.right)

        val sourceNode = compose.onNodeWithText("\"k\": 1", substring = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        sourceNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        assertEquals(ResolvedTextDirection.Ltr, layout.getParagraphDirection(0))
    }

    @Test
    fun remoteArtifactServiceLoadsBomStrippedCsvTsvJsonAndGracefulFallback() = runTest {
        ChatListApiFixture().use { api ->
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/artifact-bytes/metrics.csv" ->
                        MockResponse().setBody("\uFEFFname,score\nokou,100")
                    "/artifact-bytes/table.tsv" -> MockResponse().setBody("\uFEFFk\tv\nalpha\t1")
                    "/artifact-bytes/config.json" -> MockResponse().setBody("\uFEFF{\"ok\":true}")
                    "/artifact-bytes/broken.json" -> MockResponse().setBody("{broken")
                    else -> previous(request)
                }
            }
            val service = api.service.artifacts

            val csvUrl = api.server.url("/artifact-bytes/metrics.csv")
            val csvContent =
                service.fileContent(
                    ArtifactResource.File(csvUrl.toString(), "metrics.csv", "text/plain", null),
                    ArtifactAccess(csvUrl, "text/plain", "metrics.csv"),
                ) as ArtifactContent.Text
            assertEquals("name,score\nokou,100", csvContent.text)
            assertEquals(
                ArtifactStructuredText.Table(
                    "CSV",
                    listOf(listOf("name", "score"), listOf("okou", "100")),
                ),
                csvContent.structured,
            )

            val tsvUrl = api.server.url("/artifact-bytes/table.tsv")
            val tsvContent =
                service.fileContent(
                    ArtifactResource.File(
                        tsvUrl.toString(),
                        "table.tsv",
                        "text/tab-separated-values",
                        null,
                    ),
                    ArtifactAccess(tsvUrl, "text/tab-separated-values", "table.tsv"),
                ) as ArtifactContent.Text
            assertEquals(
                ArtifactStructuredText.Table("TSV", listOf(listOf("k", "v"), listOf("alpha", "1"))),
                tsvContent.structured,
            )

            val jsonUrl = api.server.url("/artifact-bytes/config.json")
            val jsonContent =
                service.fileContent(
                    ArtifactResource.File(jsonUrl.toString(), "config.json", "text/json", null),
                    ArtifactAccess(jsonUrl, "text/json", "config.json"),
                ) as ArtifactContent.Text
            assertEquals("{\"ok\":true}", jsonContent.text)
            assertNotNull(jsonContent.structured)
            assertEquals(
                ArtifactStructuredText.FormattedJson("{\n  \"ok\": true\n}"),
                jsonContent.structured,
            )

            val brokenUrl = api.server.url("/artifact-bytes/broken.json")
            val brokenContent =
                service.fileContent(
                    ArtifactResource.File(
                        brokenUrl.toString(),
                        "broken.json",
                        "application/json",
                        null,
                    ),
                    ArtifactAccess(brokenUrl, "application/json", "broken.json"),
                ) as ArtifactContent.Text
            assertEquals("{broken", brokenContent.text)
            assertNull(brokenContent.structured)
        }
    }

    private fun showPreview(
        title: String,
        text: String,
        structured: ArtifactStructuredText?,
        active: Boolean = true,
        onFeedback: ((CopyFeedbackNotice) -> Unit)? = null,
    ) {
        val item = ArtifactItem("doc-$title", title, ArtifactKind.File, null)
        val preview =
            ArtifactPreviewState(
                item.id,
                item,
                content = ArtifactContent.Text(text, structured = structured),
            )
        compose.setContent {
            OkouTheme(dark = false) {
                ArtifactPreview(
                    source = ViewerMediaSource.Artifact(preview, model = null),
                    position = rememberScrollState(),
                    wide = false,
                    sourceChat = null,
                    restoreSourceFocus = false,
                    onSourceFocusRestored = {},
                    onSource = {},
                    chrome = ViewerPageChrome(onFeedback = onFeedback),
                    onBrowserLaunchFailure = null,
                    active = active,
                )
            }
        }
    }

    private fun clipboard(): String? =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()
}
