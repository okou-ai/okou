package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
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
    @get:Rule val compose = createComposeRule()

    @Test
    fun safeHtmlUsesNativeStylesAndLineBreaks() {
        val source =
            "<br>\n**Use** <kbd>Ctrl</kbd>, <b>bold</b>, <i>italic</i>, x<sup>2</sup>, H<sub>2</sub>O.<br>" +
                "<s>[Old docs](https://example.org)</s> and <del>old</del>.\n\n" +
                "| Name |\n| --- |\n| Top<br/>Bottom |"
        compose.setContent {
            OkouTheme(dark = false) {
                Reply(source, links = linkActions {})
            }
        }

        val text = compose.onNodeWithText("Use Ctrl", substring = true).layout().layoutInput.text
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
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalMarkdownTimeFormat provides format) {
                    Reply(source, links = linkActions { opened += it })
                }
            }
        }
        compose.onNodeWithText("At 18:30").assertIsDisplayed()
        compose.runOnIdle {
            format = MarkdownTimeFormat(Locale.US, "America/Los_Angeles", "h:mm a")
        }
        compose.waitUntilExactlyOneExists(hasText("At 10:30 AM"), 5_000)
        compose.onNodeWithText("At 10:30 AM").performFirstLinkClick()
        assertEquals(
            "https://example.org/",
            (opened.single() as ConversationLink.Web).url.toString(),
        )
    }

    @Test
    @Config(sdk = [32, 35])
    fun clockSettingAndTimeZoneChangesRefreshTheVisibleTimestamp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        val source = "At <time datetime=\"2026-02-02T18:30:00Z\">Schedule</time>"
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Settings.System.putString(context.contentResolver, setting, "24")
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(
                        LocalMarkdownTimeFormat provides rememberMarkdownTimeFormat(),
                    ) {
                        Reply(source)
                    }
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
        compose.setContent {
            OkouTheme(dark = false) {
                Reply(source, links = linkActions { opened += it })
            }
        }
        val paragraph = compose.onNodeWithText("Color #ffffff", substring = true)
        val layout = paragraph.layout()
        assertEquals(2, layout.placeholderRects.filterNotNull().size)
        val text = layout.layoutInput.text
        val link = text.getLinkAnnotations(0, text.length).single()
        assertEquals("#123456", text.text.substring(link.start, link.end))
        paragraph.performFirstLinkClick()
        assertEquals(
            "https://example.org/",
            (opened.single() as ConversationLink.Web).url.toString(),
        )
        assertEquals(emptyList<Any>(), compose.onNodeWithText("#fefefe").layout().placeholderRects)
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
        compose.setContent {
            OkouTheme(dark = false) {
                Reply(source, links = linkActions { opened += it }, streaming = true)
            }
        }

        compose.onNodeWithText("Email").performFirstLinkClick()
        compose.onNodeWithText("user@example.org").performFirstLinkClick()
        compose.onNodeWithText("www.example.org/path!").performFirstLinkClick()
        assertEquals(ConversationLink.Mail("mailto:team@example.org?subject=Hi"), opened[0])
        assertEquals(ConversationLink.Mail("mailto:user@example.org"), opened[1])
        assertEquals(
            "https://www.example.org/path",
            (opened[2] as ConversationLink.Web).url.toString(),
        )
        val bareEmail = compose.onNodeWithText("Bare team@example.org.").layout().layoutInput.text
        assertTrue(bareEmail.getLinkAnnotations(0, bareEmail.length).isEmpty())
        val tail = compose.onNodeWithText("Visit www.example.net.").layout().layoutInput.text
        assertTrue(tail.getLinkAnnotations(0, tail.length).isEmpty())
    }

    @Test
    fun streamingLinksWaitForCompleteHtmlBoundariesAndClosedTimeFallback() {
        val opened = mutableListOf<ConversationLink>()
        val web = "https://example.org"
        val fallback = "https://example.net"
        var source by mutableStateOf("Open $web<br")
        compose.setContent {
            OkouTheme(dark = false) {
                Reply(source, links = linkActions { opened += it }, streaming = true)
            }
        }

        val partial = compose.onNodeWithText("Open $web<br").layout().layoutInput.text
        assertTrue(partial.getLinkAnnotations(0, partial.length).isEmpty())

        source =
            "Open $web<br>Next line.\n\n" +
                "www.foo. Then www.example.org<b>now</b>.\n\n" +
                """<time datetime="bad">$fallback."""
        val promotedWeb = hasText("Open $web\nNext line.")
        compose.waitUntilExactlyOneExists(promotedWeb, 5_000)
        compose.onNode(promotedWeb).performFirstLinkClick()
        val domains =
            compose.onNodeWithText("www.foo. Then www.example.orgnow.").layout().layoutInput.text
        val link = domains.getLinkAnnotations(0, domains.length).single()
        assertEquals("www.example.org", domains.text.substring(link.start, link.end))
        compose.onNodeWithText(domains.text).performFirstLinkClick()
        val pending = compose.onNodeWithText(fallback, substring = true).layout().layoutInput.text
        assertTrue(pending.getLinkAnnotations(0, pending.length).isEmpty())

        source += "</time>"
        val promotedFallback = hasText("$fallback.")
        compose.waitUntilExactlyOneExists(promotedFallback, 5_000)
        compose.onNode(promotedFallback).performFirstLinkClick()
        assertEquals(
            listOf("$web/", "https://www.example.org/", "$fallback/"),
            opened.map { (it as ConversationLink.Web).url.toString() },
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
        compose.setContent {
            OkouTheme(dark = false) {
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

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single()
    }

    private fun SemanticsNodeInteraction.assertSwatches(count: Int) {
        val layout = layout()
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
