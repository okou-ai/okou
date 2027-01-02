package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.feature.workspaceselection.R as SelectionR
import ai.okou.android.settings.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

class CachedAutoModelApplication : DraftModelRootApplication() {
    @Volatile var failModels = true

    override fun onCreate() {
        super.onCreate()
        // Earlier installations can have a saved Auto selection without a refresh time.
        defaultModelStore.save(
            WorkspaceIdentity(
                BuildConfig.API_ORIGIN,
                "user-a",
                "session-a",
                "org-a",
                scopeHash(listOf("org:member")),
            ),
            DefaultModelRecord(confirmed = DefaultModelPreference("auto", null, emptyMap())),
        )
        val previous = fixture.chats.commandResponse
        fixture.chats.commandResponse = { request ->
            if (failModels && request.requestUrl?.encodedPath == "/api/v2/models")
                """{"code":"BAD_REQUEST","message":"Unavailable"}""".toJsonResponse(400)
            else previous(request)
        }
    }
}

@Config(application = DraftModelRootApplication::class)
internal class ChatOptionsModelNavigationTest : ChatComposerRootTestFixture() {
    @Test
    fun defaultModelSheetSurvivesRecreationAfterClosingItsEffortMenu() {
        val _ = startDraftApp()
        waitDesc("Settings")
        compose.openChatListSettings()
        awaitMatch(hasText("Default model") and isEnabled()).assertIsDisplayed().performClick()
        chooseValue("chat-model-effort", "Medium")
        val model = node(modelRow("GPT 5.6 Sol")).assertIsDisplayed()

        // The sheet still owns the Models group after its nested menu closes.
        withQualifiers("en-rUS-w400dp-h280dp-land-notnight", recreate = ::recreate) {
            model.assertIsDisplayed()
            modelPickerBack().clickAndExpect { waitGone(hasTestTag("model-picker")) }
            text("Signed in").assertIsDisplayed()
            text("Default model").assertIsNotDisplayed()
        }
    }

    @Test
    fun returningToADraftModelRestoresItsEffortAndResetsSpeed() {
        val _ = startDraftApp()
        clickThrough(text("New Message"), input())
        awaitMatch(modelMark("GPT 5.6 Sol") and isEnabled()).performClick()
        chooseValue("chat-model-effort", "High")
        chooseValue("chat-model-speed", "Fast")
        chooseModel("Claude Sonnet 5")
        tag("chat-model-speed").assertDoesNotExist()
        chooseModel("GPT 5.6 Sol")
        tag("chat-model-effort").assertTextContains("High")
        tag("chat-model-speed").assertTextContains("Standard")
        modelPickerBack().clickAndExpect { waitGone(hasTestTag("model-picker")) }
        node(modelMark("GPT 5.6 Sol")).assertIsEnabled()
    }

    @Test
    @Config(application = CachedAutoModelApplication::class)
    fun failedCatalogShowsCachedAutoUntilReopenConfirmsTheNewServerSelection() {
        val app = startApp<CachedAutoModelApplication>()
        clickThrough(text("New Message"), tag("message_input"))
        val mark = hasTestTag("composer-model")
        waitExists(mark and isEnabled())
        node(modelMark("Okou")).assertIsDisplayed().clickAndExpect { waitTag("model-picker") }
        waitExists(politeLiveRegion and hasText("Couldn’t load") and inTag("model-picker"))
        tag("chat-model-list").assertDoesNotExist()
        modelPickerBack().clickAndExpect { waitGone(hasTestTag("model-picker")) }
        app.failModels = false
        node(mark).clickAndExpect { waitExists(modelRow("GPT 5.6 Sol")) }
        modelPickerBack().clickAndExpect { waitExists(modelMark("GPT 5.6 Sol") and isEnabled()) }
    }

    @Test
    fun switchFailureClearsTheDraftComposerAndKeepsItsDeadlineInTheModelPicker() {
        val _ = startDraftApp()
        clickThrough(text("New Message"), tag("message_input"))
        val picker = hasTestTag("composer-model") and isEnabled()
        waitExists(picker)
        val failure = hasText(str(SelectionR.string.auth_switch_workspace_failed))
        tapUnavailableWorkspaceNotification()
        waitExists(failure and inTag("conversation_feedback"))
        val feedback = tag("conversation_feedback").displayedBounds()
        assertTrue(feedback.bottom + 8.dp <= tag("chat_composer").bounds().top)
        advance(2_000)
        node(picker).performClick()
        awaitMatch(failure and inTag("model-picker")).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        dismissByDragHandle()
        waitGone(hasTestTag("model-picker"))
        node(failure and inTag("conversation_feedback")).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        advanceAndExpect(3_500) { assertMissingThenDisplayed(node(failure), tag("chat_composer")) }
    }

    private inline fun <reified A : DraftModelRootApplication> startApp(
        releaseSend: Boolean = false,
        configure: (A) -> Unit = {},
    ): A =
        (compose.activity.application as A).also { app ->
            cleanupApplication = app
            configure(app)
            app.contextGate.countDown()
            if (releaseSend) app.sendGate.countDown()
        }

    private fun startDraftApp(
        releaseSend: Boolean = false,
        configure: (DraftModelRootApplication) -> Unit = {},
    ): DraftModelRootApplication = startApp(releaseSend, configure)

    private fun inTag(name: String) = hasAnyAncestor(hasTestTag(name))

    private fun modelPickerBack() = node(hasContentDescription("Back") and inTag("model-picker"))
}
