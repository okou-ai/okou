package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class OptionsActionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val store = ViewModelStore()
    private val api = OptionsTestComposer()
    private val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    @After
    fun dispose() {
        compose.runOnUiThread { store.clear() }
    }

    @Test
    fun switcherSheetDisplaysDescriptionsSwitchesPreviewAndPrefillsComposer() {
        val request = optionsFixtureRequest()
        val prefilled = mutableListOf<String>()
        render(onFollowup = { prefilled += it }) { OptionsActionCard(request) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithText("Choose outreach angle").assertIsDisplayed()
        compose.onNodeWithText("Variables can be refined after confirming.").assertIsDisplayed()
        compose.onNodeWithText("name", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{name}}", substring = true).assertDoesNotExist()
        compose.onNodeWithText("{{kept_in_code}}", substring = true).assertIsDisplayed()

        compose.onNodeWithTag("options-action-selector").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Opens with mutual context"), 5_000)
        compose.onNodeWithText("Short value proposition for busy leads").assertIsDisplayed()
        compose.onNodeWithText("Warm intro").performClick()

        compose.waitUntilAtLeastOneExists(hasText("first_name", substring = true), 5_000)
        compose.onNodeWithText("topic", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("options-action-prefill").performClick()
        compose.runOnIdle {
            assertEquals(listOf("Tweak Warm intro to sound more casual"), prefilled)
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun previewKeepsRawHtmlLiteralAndHighlightsOnlyNonBlankTemplateVariables() {
        val payload =
            optionsFixturePayload(
                note = null,
                options =
                    """[{"id":"only","label":"Only","preview":"<b>Literal</b> {{recipient}} {{   }} `{{in_code}}`\n\n<div>Block {{company}}</div>"}]""",
                actions = """[{"type":"confirm","label":"Send"}]""",
            )
        val request = optionsFixtureRequest(payload)
        render { OptionsActionCard(request) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithTag("options-action-selector").assertDoesNotExist()
        compose.onNodeWithTag("options-action-prefill").assertDoesNotExist()
        compose.onNodeWithTag("options-action-note").assertDoesNotExist()
        compose.onNodeWithText("<b>Literal</b>", substring = true).assertIsDisplayed()
        compose.onNodeWithText("recipient", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{recipient}}", substring = true).assertDoesNotExist()
        compose.onNodeWithText("{{   }}", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{in_code}}", substring = true).assertIsDisplayed()
        compose.onNodeWithText("<div>Block ", substring = true).assertIsDisplayed()
        compose.onNodeWithText("company", substring = true).assertIsDisplayed()
        compose.onNodeWithText("{{company}}", substring = true).assertDoesNotExist()
    }

    @Test
    fun confirmSubmitsAndLocksCardWithConfirmedOptionLabel() {
        val request = optionsFixtureRequest()
        render(onFollowup = {}) { OptionsActionCard(request) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithTag("options-action-selector").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Warm intro"), 5_000)
        compose.onNodeWithText("Warm intro").performClick()

        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("options-action-confirmed"), 5_000)
        compose.onNodeWithTag("options-action-confirmed").assert(hasText("Warm intro"))
        compose.onNodeWithTag("options-action-confirmed").assert(politeLiveRegion)
        compose.onNodeWithTag("options-action-confirm").assertDoesNotExist()
        compose.onNodeWithTag("options-action-prefill").assertDoesNotExist()
        compose.onNodeWithTag("options-action-selector").assertIsNotEnabled()
        compose.runOnIdle {
            val sent = api.writes.single()
            assertEquals(request.requestId, sent.clientEventId)
            assertEquals(
                ChatOptionsSelection(request.requestId, "warm", "Warm intro"),
                parseChatOptionsSelectionMessage(sent.prompt.orEmpty(), request.requestId),
            )
        }
    }

    @Test
    fun writeFailureAnnouncesErrorAndAllowsRetryWithoutLosingSelection() {
        var shouldFail = true
        api.send = { if (shouldFail) throw ApiFailure.Network(IOException("offline")) }
        val request = optionsFixtureRequest()
        render(onFollowup = {}) { OptionsActionCard(request) }

        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntilAtLeastOneExists(
            hasText("Couldn’t submit your selection. Try again."),
            5_000,
        )
        compose
            .onNodeWithText("Couldn’t submit your selection. Try again.")
            .assert(politeLiveRegion)
        compose.onNodeWithTag("options-action-confirm").assertIsEnabled()

        shouldFail = false
        compose.onNodeWithTag("options-action-confirm").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("options-action-confirmed"), 5_000)
        compose.onNodeWithTag("options-action-confirmed").assert(hasText("Direct pitch"))
    }

    @Test
    fun readFailureShowsNoteWhileKeepingControlsUsableAnd404ShowsUnavailable() {
        api.observe = { _, _ -> throw ApiFailure.Network(IOException("timeout")) }
        val request = optionsFixtureRequest()
        render(onFollowup = {}) { OptionsActionCard(request) }

        compose.waitUntilAtLeastOneExists(
            hasText("Couldn’t check this request. You can still submit."),
            5_000,
        )
        compose.onNodeWithTag("options-action-confirm").assertIsEnabled()
        compose.onNodeWithTag("options-action-prefill").assertIsEnabled()
    }

    @Test
    fun notFoundStatusRendersUnavailableCard() {
        api.observe = { _, _ -> throw ApiFailure.Http(404, null, "Not found", null) }
        val request = optionsFixtureRequest()
        render(onFollowup = {}) { OptionsActionCard(request) }

        compose.waitUntilAtLeastOneExists(hasTestTag("conversation_unavailable_action_card"), 5_000)
        compose.onNodeWithTag("options-action-card").assertDoesNotExist()
    }

    @Test
    fun validTableLinkStaysInlineWhileStandaloneInvalidLinkShowsUnavailable() {
        val valid = optionsFixtureLink()
        val invalid = optionsFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        val opened = mutableListOf<ConversationLink>()
        render(onFollowup = {}) {
            HistoryMarkdown(
                source = "| Plan |\n| --- |\n| [Inspect]($valid) |\n\n$invalid",
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "msg-options",
                artifactTurnKey = "",
                actionContext = ConversationActionContext(CHAT_PERSONAL),
                links =
                    ConversationLinkActions(
                        open = { link, _ -> opened += link },
                        restoreKey = null,
                        restored = {},
                    ),
            )
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("conversation_unavailable_action_card"), 5_000)
        compose.onNodeWithText("Inspect").performFirstLinkClick()
        compose.runOnIdle { assertEquals(1, opened.size) }
    }

    @Test
    fun narrowWidthAt200PercentFontScaleWrapsControlsWithinBounds() {
        val request = optionsFixtureRequest()
        render(onFollowup = {}) {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                OptionsActionCard(request, modifier = Modifier.width(320.dp))
            }
        }
        compose.waitUntilAtLeastOneExists(
            hasTestTag("options-action-confirm") and isEnabled(),
            5_000,
        )
        val cardBounds = compose.onNodeWithTag("options-action-card").getUnclippedBoundsInRoot()
        val confirmBounds =
            compose
                .onNode(
                    hasTestTag("options-action-confirm") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("options-action-card")),
                )
                .getUnclippedBoundsInRoot()
        val prefillBounds =
            compose
                .onNode(
                    hasTestTag("options-action-prefill") and
                        hasClickAction() and
                        hasAnyAncestor(hasTestTag("options-action-card")),
                )
                .getUnclippedBoundsInRoot()
        assertTrue(confirmBounds.right <= cardBounds.right + 1.dp)
        assertTrue(prefillBounds.right <= cardBounds.right + 1.dp)
        assertFalse(
            confirmBounds.left < prefillBounds.right &&
                prefillBounds.left < confirmBounds.right &&
                confirmBounds.top < prefillBounds.bottom &&
                prefillBounds.top < confirmBounds.bottom,
        )
    }

    private fun render(
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        onFollowup: ((String) -> Unit)? = null,
        content: @Composable () -> Unit,
    ) {
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                optionsActions =
                    OptionsActionModel(
                        api,
                        history,
                        {},
                        { throw it },
                        scope,
                    ),
            )
        }
        store.put("cards", cards)
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalConversationActionCards provides cards,
                    LocalConversationFollowup provides onFollowup,
                ) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }
}
