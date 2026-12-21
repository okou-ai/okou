package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.textLayoutResult
import ai.okou.android.withKeyboardInput
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h840dp", application = TestOkouApplication::class)
class ConversationMarkdownRichInlineLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val notices = mutableListOf<CopyFeedbackNotice>()

    @Test
    fun safeHtmlUsesNativeStylesAndLineBreaks() {
        val source =
            "<br>\n**Use** <kbd>Ctrl</kbd>, <b>bold</b>, <i>italic</i>, x<sup>2</sup>, H<sub>2</sub>O.<br>" +
                "<s>[Old docs](https://example.org)</s> and <del>old</del>.\n\n" +
                "| Name |\n| --- |\n| Top<br/>Bottom |"
        setReply(source, onOpen = {})

        val text = compose.onNodeWithText("Use Ctrl", substring = true).annotatedText()
        assertEquals("\nUse Ctrl, bold, italic, x2, H2O.\nOld docs and old.", text.text)
        assertTrue(
            text.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold &&
                    text.text.substring(it.start, it.end) == "Use"
            },
        )
        assertTrue(text.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
        assertTrue(
            text.spanStyles.any {
                it.item.fontFamily == FontFamily.Monospace &&
                    it.item.fontWeight == FontWeight.Medium
            },
        )
        assertTrue(text.spanStyles.any { it.item.baselineShift == BaselineShift.Superscript })
        assertTrue(text.spanStyles.any { it.item.baselineShift == BaselineShift.Subscript })
        val decoration =
            text.getLinkAnnotations(0, text.length).single().item.styles?.style?.textDecoration
        assertTrue(decoration?.contains(TextDecoration.LineThrough) == true)
        assertTrue(decoration?.contains(TextDecoration.Underline) == true)
        compose.onNodeWithText("Top\nBottom").assertIsDisplayed()
    }

    @Test
    fun changingTimeFormatRefreshesEmphasizedLinkLabel() {
        val opened = mutableListOf<ConversationLink>()
        val source =
            "At [**<time datetime=\"2026-02-02T18:30:00Z\">Schedule</time>**](https://example.org)"
        var format by mutableStateOf(MarkdownTimeFormat(Locale.US, "UTC", "HH:mm"))
        setLightContent {
            CompositionLocalProvider(LocalMarkdownTimeFormat provides format) {
                Reply(source, links = linkActions { opened += it })
            }
        }
        compose.onNodeWithText("At 18:30").assertIsDisplayed()
        compose.runOnIdle {
            format = MarkdownTimeFormat(Locale.US, "America/Los_Angeles", "h:mm a")
        }
        compose.waitUntilExactlyOneExists(hasText("At 10:30 AM"), 5_000)
        compose.onNodeWithText("At 10:30 AM").performFirstLinkClick()
        assertEquals("https://example.org/", opened.single().webUrl())
    }

    @Test
    @Config(sdk = [32, 35])
    fun clockSettingAndTimeZoneChangesRefreshTheVisibleTimestamp() {
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        if (Build.VERSION.SDK_INT == 32) {
            shadowOf(context)
                .grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        val source = "At <time datetime=\"2026-02-02T18:30:00Z\">Schedule</time>"
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Settings.System.putString(context.contentResolver, setting, "24")
            setLightContent {
                CompositionLocalProvider(
                    LocalMarkdownTimeFormat provides rememberMarkdownTimeFormat(),
                ) {
                    Reply(source)
                }
            }
            compose.onNodeWithText("18:30", substring = true).assertIsDisplayed()

            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.waitUntilExactlyOneExists(hasText("10:30", substring = true), 3_000)
            compose.runOnIdle { Settings.System.putString(context.contentResolver, setting, "12") }
            compose.waitUntilExactlyOneExists(hasText("AM", substring = true), 3_000)
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun swatchesSitInlineWithoutEnteringLinkLabelsOrCodeBlocks() {
        val source =
            "Color #ffffff [#123456](https://example.org) `#000000` `pink #ff00ff`.\n\n" +
                "```\n#fefefe\n```"
        val opened = mutableListOf<ConversationLink>()
        setReply(source, onOpen = { opened += it })
        val paragraph = compose.onNodeWithText("Color #ffffff", substring = true)
        assertEquals(2, paragraph.textLayoutResult().placeholderRects.filterNotNull().size)
        assertEquals("#123456", paragraph.singleLinkLabel())
        paragraph.performFirstLinkClick()
        assertEquals("https://example.org/", opened.single().webUrl())
        assertEquals(
            emptyList<Any>(),
            compose.onNodeWithText("#fefefe").textLayoutResult().placeholderRects,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shareAndFindSwatchesFitAtLargeFontScaleInRtlAndDarkTheme() {
        var dark by mutableStateOf(false)
        var selected by mutableStateOf(false)
        val source = "ألوان #ffffff و `#000000`"
        val message =
            HistoryMessage(
                "swatches",
                "run",
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, source)),
            )
        compose.setContent {
            OkouTheme(dark = dark) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalDensity provides Density(LocalDensity.current.density, 2f),
                ) {
                    Column {
                        ConversationShareChoice(
                            message,
                            selected,
                            onClick = { selected = !selected },
                        )
                        Reply(
                            "بحث #FfFfFf",
                            highlight =
                                ConversationFindHighlight(
                                    ConversationFindTarget("reply", markdownBlockPath = "0"),
                                    reveal = null,
                                ),
                        )
                    }
                }
            }
        }
        val row = compose.onNodeWithTag("conversation_share_choice_swatches").assertIsOff()
        val body = compose.onNodeWithText("ألوان", substring = true, useUnmergedTree = true)
        body.assertIsDisplayed().assertSwatches(2)
        row.performClick().assertIsOn()
        compose.runOnIdle { dark = true }
        body.assertIsDisplayed().assertSwatches(2)
        compose.onNodeWithText("بحث", substring = true).assertIsDisplayed().assertSwatches(1)
    }

    @Test
    fun mailAndWwwLinksDispatchTheIntendedTargetsWhileStreamingTailStaysPlain() {
        val opened = mutableListOf<ConversationLink>()
        val source =
            "[Email](mailto:team@example.org?subject=Hi)\n\n" +
                "<user@example.org>\n\n" +
                "<b>www.example.org/path</b>!\n\n" +
                "Bare team@example.org.\n\n" +
                "Visit www.example.net."
        setReply(source, onOpen = { opened += it }, streaming = true)

        compose.onNodeWithText("Email").performFirstLinkClick()
        compose.onNodeWithText("user@example.org").performFirstLinkClick()
        compose.onNodeWithText("www.example.org/path!").performFirstLinkClick()
        assertEquals(ConversationLink.Mail("mailto:team@example.org?subject=Hi"), opened[0])
        assertEquals(ConversationLink.Mail("mailto:user@example.org"), opened[1])
        assertEquals("https://www.example.org/path", opened[2].webUrl())
        compose.onNodeWithText("Bare team@example.org.").assertNoLinks()
        compose.onNodeWithText("Visit www.example.net.").assertNoLinks()
    }

    @Test
    fun streamingLinksWaitForCompleteHtmlBoundariesAndClosedTimeFallback() {
        val opened = mutableListOf<ConversationLink>()
        val web = "https://example.org"
        val fallback = "https://example.net"
        var source by mutableStateOf("Open $web<br")
        setLightContent { Reply(source, links = linkActions { opened += it }, streaming = true) }

        compose.onNodeWithText("Open $web<br").assertNoLinks()

        source =
            "Open $web<br>Next line.\n\n" +
                "www.foo. Then www.example.org<b>now</b>.\n\n" +
                """<time datetime="bad">$fallback."""
        val promotedWeb = hasText("Open $web\nNext line.")
        compose.waitUntilExactlyOneExists(promotedWeb, 5_000)
        compose.onNode(promotedWeb).performFirstLinkClick()
        val domains = compose.onNodeWithText("www.foo. Then www.example.orgnow.")
        assertEquals("www.example.org", domains.singleLinkLabel())
        domains.performFirstLinkClick()
        compose.onNodeWithText(fallback, substring = true).assertNoLinks()

        source += "</time>"
        val promotedFallback = hasText("$fallback.")
        compose.waitUntilExactlyOneExists(promotedFallback, 5_000)
        compose.onNode(promotedFallback).performFirstLinkClick()
        assertEquals(
            listOf("$web/", "https://www.example.org/", "$fallback/"),
            opened.map { it.webUrl() },
        )
    }

    @Test
    fun streamingArtifactAndActionCardsAppearWhenAdjacentTagsComplete() {
        val artifactName = "ab12cd34ef.pdf"
        val artifact = "/artifacts/$artifactName"
        val threadId = "11111111-1111-4111-8111-111111111111"
        val action = "https://app.okou.ai/browsers/$threadId"
        val openedArtifacts = mutableListOf<String>()
        val openedLinks = mutableListOf<ConversationLink>()
        var source by mutableStateOf("$artifact<br")
        setLightContent {
            HistoryMarkdown(
                source,
                MaterialTheme.typography.bodyLarge,
                artifacts =
                    ChatArtifactActions(
                        open = { link, _ -> openedArtifacts += link },
                        restoreKey = null,
                        restored = {},
                    ),
                messageId = "reply",
                artifactTurnKey = "reply",
                links = linkActions { openedLinks += it },
                requireUrlTerminator = true,
                actionContext = ConversationActionContext(threadId),
            )
        }

        compose.onNodeWithText("$artifact<br").assertIsDisplayed()
        val artifactCard = hasText(artifactName) and hasClickAction()
        compose.onNode(artifactCard).assertDoesNotExist()
        source = "$artifact<br>Summary.\n\n$action<b"
        compose.waitUntilExactlyOneExists(artifactCard, 5_000)
        compose.onNode(artifactCard).performClick()
        compose.onNodeWithText("Summary.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("$action<b").assertIsDisplayed()
        compose.onNode(hasTestTag("browser-session-card")).assertDoesNotExist()

        source += ">Proceed</b>"
        val actionCard = hasTestTag("browser-session-card") and hasClickAction()
        compose.waitUntilExactlyOneExists(actionCard, 5_000)
        compose.onNode(actionCard).performClick()
        assertEquals(listOf(artifact), openedArtifacts)
        assertTrue(openedLinks.isEmpty())
        assertEquals(
            action,
            shadowOf(ApplicationProvider.getApplicationContext<TestOkouApplication>())
                .nextStartedActivity
                .dataString,
        )
    }

    @Test
    fun touchFindCompletesTimelinePositioningBeforeScrollingToAnOffscreenCell() {
        val target = ConversationFindTarget("reply", null)
        val horizontal = ScrollState(0)
        val ready = mutableStateOf(false)
        var offsetAtPositioning = -1
        val reveal: suspend (LayoutCoordinates) -> Unit = {
            offsetAtPositioning = horizontal.value
            target.finishPositioning()
        }
        compose.setContent {
            MaterialTheme {
                Row(Modifier.width(160.dp).horizontalScroll(horizontal)) {
                    Spacer(Modifier.width(240.dp))
                    val hit =
                        ConversationFindHighlight(
                            target,
                            reveal.takeIf { ready.value && !target.positioned },
                        )
                    Text("Launch", Modifier.width(120.dp).conversationFindHighlight(hit))
                }
            }
        }

        compose.runOnIdle {
            assertEquals(-1, offsetAtPositioning)
            ready.value = true
        }
        compose.onNodeWithText("Launch").assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle {
            assertTrue(target.positioned)
            assertEquals(0, offsetAtPositioning)
            assertTrue(horizontal.value > 0)
        }
    }

    @Test
    fun keyboardFindFocusesOnlyTheMatchingNestedParagraph() = compose.withKeyboardInput {
        val sibling = "Build passed"
        val match = "Confirm the release owner."
        val source = "1. Review the rollout\n   - $sibling\n   - $match\n2. Notify the team"
        val start = source.indexOf(match)
        val message =
            HistoryMessage(
                "reply",
                null,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, source)),
            )
        val target = message.workspaceSearchTarget(start until start + match.length, false)
        compose.setContent {
            MaterialTheme {
                Reply(source, highlight = ConversationFindHighlight(target, reveal = {}))
            }
        }
        val focused = hasTestTag("conversation_find_hit") and isFocused()
        compose.waitUntilExactlyOneExists(focused, 5_000)
        compose.onNode(focused).assertIsDisplayed().assertTextEquals(match)
        compose.onNodeWithText(sibling).assertIsDisplayed()
    }

    @Test
    fun conversationMarkdownUsesItsFormattedHeightOnTheFirstLayout() {
        val source = "# Title\n${"\n".repeat(8)}**Subtitle**"
        val replyHeights = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(160.dp).onSizeChanged { replyHeights += it.height }) {
                    Reply(source)
                }
            }
        }
        compose.waitUntilExactlyOneExists(hasText("Title"), 5_000)
        compose.runOnIdle { assertEquals(listOf(replyHeights.last()), replyHeights) }
    }

    @Test
    @Config(qualifiers = "en-rUS-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wrappedConversationLinkShowsOnSurfaceInkOverTheReplyBackground() {
        val onSurface = Color.Blue
        val secondaryContainer = Color.Magenta
        val text = buildAnnotatedString {
            append("0123456789 ")
            pushStringAnnotation(ConversationLinkAnnotation, "/chats/$CHAT_IN_PROJECT")
            append("设计稿对话")
            pop()
            append(" · END")
        }
        compose.setContent {
            MaterialTheme(
                colorScheme =
                    lightColorScheme(
                        onSurface = onSurface,
                        secondaryContainer = secondaryContainer,
                    ),
            ) {
                ConversationLinkText(
                    text,
                    TextStyle(
                        color = Color.Black,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 16.sp,
                        lineHeight = 24.sp,
                    ),
                    "test-link",
                    linkActions {},
                    Modifier.width(154.dp)
                        .background(Color.White)
                        .testTag("conversation-link-text"),
                )
            }
        }

        val node = compose.onNodeWithTag("conversation-link-text")
        val layout = node.textLayoutResult()
        val rendered = layout.layoutInput.text
        val link = rendered.getLinkAnnotations(0, rendered.length).single()
        val icon = checkNotNull(layout.placeholderRects.single())
        assertEquals(20f, icon.width, 0f)
        assertEquals(16f, icon.height, 0f)
        assertEquals(0, layout.getLineForOffset(link.start + 1))
        assertEquals(1, layout.getLineForOffset(link.end - 1))

        val pixels = node.captureToImage().toPixelMap()
        fun containsColor(color: Color, xs: IntRange, ys: IntRange) = ys.any { y ->
            xs.any { x -> pixels[x, y] == color }
        }

        val firstLine = layout.getLineTop(0).toInt() until layout.getLineBottom(0).toInt()
        val secondLine = layout.getLineTop(1).toInt() until layout.getLineBottom(1).toInt()
        assertTrue(
            "Inline icon uses OnSurface",
            containsColor(onSurface, icon.left.toInt() until icon.right.toInt(), firstLine),
        )
        assertEquals(
            "Spacing after the icon shows the reply background",
            Color.White,
            pixels[icon.right.toInt() - 2, icon.center.y.toInt()],
        )
        assertTrue(
            "First line of the label uses OnSurface",
            containsColor(onSurface, icon.right.toInt() until pixels.width, firstLine),
        )
        assertTrue(
            "Wrapped label uses OnSurface",
            containsColor(onSurface, 0 until pixels.width, secondLine),
        )
        assertFalse(
            "Resting link has no selected container fill",
            containsColor(secondaryContainer, 0 until pixels.width, 0 until pixels.height),
        )
    }

    @Test
    fun keyboardCopiesOnlyTheNestedTableWithItsEmptyCells() = compose.withKeyboardInput {
        showTable(
            "| Other |\n| --- |\n| Previous |\n\n" +
                "> | ID | Description | Due |\n> | --- | --- | --- |\n" +
                "> | 1 | **Code**<br>review | |\n> | 2 | Ship | Fri |\n\nOutside",
        )
        val copy = compose.onAllNodesWithContentDescription("Copy table")[1]
        copy.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        copy.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals("ID\tDescription\tDue\n1\tCode review\t\n2\tShip\tFri", clipboard())
        assertTrue(notices.isEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyColumnLeavesRoomForLongValuesAndTheActionStaysFixedWhenScrolled() {
        val task = "Update the release notes before publishing"
        showTable(
            "| ID | Task | Due |\n| --- | --- | --- |\n| 1 | $task | Fri |\n| 2 | Draft | Mon |",
        )
        val copy = compose.onNodeWithContentDescription("Copy table")
        val bounds = copy.getUnclippedBoundsInRoot()
        val key = compose.onNodeWithText("ID").getUnclippedBoundsInRoot()
        val value = compose.onNodeWithText("Task").getUnclippedBoundsInRoot()
        assertTrue("key=$key, value=$value", value.left - key.left < 112.dp)
        val grid =
            compose.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
            )
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(300f, 0f)) }
        compose.waitUntil(5_000) {
            grid
                .fetchSemanticsNode()
                .config[SemanticsProperties.HorizontalScrollAxisRange]
                .value() > 0f
        }
        compose.onNodeWithText("Fri").assertIsDisplayed()
        assertEquals(bounds, copy.getUnclippedBoundsInRoot())
        copy.performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals("ID\tTask\tDue\n1\t$task\tFri\n2\tDraft\tMon", clipboard())
        assertTrue(notices.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp-420dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun boldAndMonospaceValuesFitBesideAWideColumn() {
        showTable(
            "| Status | Team | Notes |\n| --- | --- | --- |\n" +
                "| **Completed** | `AndroidTeam` | Follow the route past the station to the office |",
        )
        assertSingleLine("Completed")
        assertSingleLine("AndroidTeam")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h840dp-420dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatLinkAndColorFitTheirInlineIconsBesideAWideColumn() {
        val note = "Follow the route past the station to the office"
        var opened: ConversationLink? = null
        showTable(
            "| Thread | Color | Notes |\n| --- | --- | --- |\n" +
                "| [Release](/chats/$CHAT_IN_PROJECT) | #336699 | $note |",
            links = linkActions { opened = it },
        )
        assertSingleLine("Release", withIcon = true)
        assertSingleLine("#336699", withIcon = true)
        compose.onNodeWithText("Release", substring = true).performFirstLinkClick()
        assertEquals(ConversationLink.Chat(CHAT_IN_PROJECT, null), opened)
        compose.onNodeWithContentDescription("Copy table").performClick()
        compose.waitUntil(5_000) { clipboard() != null }
        assertEquals(
            "Thread\tColor\tNotes\nRelease (/chats/$CHAT_IN_PROJECT)\t#336699\t$note",
            clipboard(),
        )
    }

    @Test
    @Config(fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortImageCardKeepsItsTitleAndOpensBesideALongValue() {
        val image = "https://a.okou.io/aaaaaaaaaa.png"
        var opened: String? = null
        showTable(
            "| Fig | Notes |\n| --- | --- |\n| [Map]($image) | Follow the route past the station |",
            ChatArtifactActions({ link, _ -> opened = link }, null, {}),
        )
        assertSingleLine("Map")
        assertSingleLine("Image")
        compose.onNodeWithText("Map").performClick()
        assertEquals(image, opened)
    }

    private fun assertSingleLine(label: String, withIcon: Boolean = false) {
        val node =
            compose
                .onNodeWithText(label, substring = withIcon, useUnmergedTree = true)
                .assertIsDisplayed()
        val layout = node.textLayoutResult()
        if (withIcon) assertTrue(label, checkNotNull(layout.placeholderRects.single()).width > 0f)
        assertEquals(label, 1, layout.lineCount)
        assertFalse(label, layout.didOverflowHeight || layout.isLineEllipsized(0))
        // String semantics can rebuild a wider paragraph. Check the rendered line instead.
        val visible = node.fetchSemanticsNode().boundsInRoot
        assertTrue(label, layout.getLineRight(0) <= visible.width + 1f)
        assertEquals(label, layout.size.height.toFloat(), visible.height, 1f)
    }

    private fun clipboard() =
        compose.activity
            .getSystemService(ClipboardManager::class.java)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    private fun showTable(
        source: String,
        artifacts: ChatArtifactActions? = null,
        links: ConversationLinkActions? = null,
    ) {
        val copy = ConversationCopyActions { notices.add(it) }
        setLightContent {
            CompositionLocalProvider(LocalConversationCopy provides copy) {
                HistoryMarkdown(
                    source,
                    MaterialTheme.typography.bodyLarge,
                    artifacts,
                    "reply",
                    "turn",
                    links = links,
                )
            }
        }
    }

    private fun setLightContent(content: @Composable () -> Unit) = compose.setContent {
        OkouTheme(dark = false) { content() }
    }

    private fun setReply(
        source: String,
        onOpen: ((ConversationLink) -> Unit)? = null,
        streaming: Boolean = false,
    ) = setLightContent { Reply(source, links = onOpen?.let(::linkActions), streaming = streaming) }

    private fun ConversationLink.webUrl() = (this as ConversationLink.Web).url.toString()

    private fun linkActions(onOpen: (ConversationLink) -> Unit) =
        ConversationLinkActions(
            open = { link, _ -> onOpen(link) },
            restoreKey = null,
            restored = {},
        )

    @Composable
    private fun Reply(
        source: String,
        links: ConversationLinkActions? = null,
        highlight: ConversationFindHighlight? = null,
        streaming: Boolean = false,
    ) {
        HistoryMarkdown(
            source,
            MaterialTheme.typography.bodyLarge,
            artifacts = null,
            messageId = "reply",
            artifactTurnKey = "reply",
            links = links,
            highlight = highlight,
            requireUrlTerminator = streaming,
        )
    }

    private fun SemanticsNodeInteraction.annotatedText() = textLayoutResult().layoutInput.text

    private fun SemanticsNodeInteraction.assertNoLinks() =
        annotatedText().let { assertTrue(it.getLinkAnnotations(0, it.length).isEmpty()) }

    private fun SemanticsNodeInteraction.singleLinkLabel() =
        annotatedText().let { text ->
            val link = text.getLinkAnnotations(0, text.length).single()
            text.text.substring(link.start, link.end)
        }

    private fun SemanticsNodeInteraction.assertSwatches(count: Int) {
        val layout = textLayoutResult()
        val swatches = layout.placeholderRects.filterNotNull()
        assertEquals(count, swatches.size)
        assertTrue(
            "Swatches $swatches exceed text width " + layout.size.width,
            swatches.all {
                it.width > it.height && it.left >= 0 && it.right <= layout.size.width + 1
            },
        )
    }
}
