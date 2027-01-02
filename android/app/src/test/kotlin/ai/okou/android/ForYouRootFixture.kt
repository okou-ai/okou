package ai.okou.android

import ai.okou.android.api.generated.ChatThreadMetadata
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.foryou.*
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.util.UUID
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

class ForYouRootApplication : TestOkouApplication() {
    internal val feed = ForYouApiFixture()
    internal val proactive = feed.composer.chats.installProactiveSettings()
    internal val summaryRequested = CountDownLatch(1)
    internal val releaseSummary = CountDownLatch(1)
    @Volatile internal var afterSourceResponse: suspend (ChatThreadMetadata?) -> Unit = {}

    override fun onCreate() {
        feed.beforeSummary = {
            summaryRequested.signalAndAwait { releaseSummary.await() }
        }
        chatService = feed.composer.workspace
        composerService = feed.composer.service
        workflows = feed.composer.workspace.workflowService
        proactivePreferencesService = feed.composer.workspace.settings.proactivePreferences
        forYouService =
            object : ForYouService by feed.service {
                override suspend fun source(id: String) =
                    feed.service.source(id).also { afterSourceResponse(it) }
            }
        journalStore =
            ComposerJournalStore(this, noBackupFilesDir.resolve("feed-${UUID.randomUUID()}"))
        super.onCreate()
    }

    internal fun close(
        compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>,
    ) {
        releaseSummary.countDown()
        feed.use {
            try {
                compose.closeAndDrainReadyJobs()
            } finally {
                runBlocking { checkNotNull(journalStore).close() }
            }
        }
    }
}

@Config(sdk = [35], application = ForYouRootApplication::class)
internal abstract class ForYouRootFixture : MainActivityFixture() {
    protected val application
        get() = RuntimeEnvironment.getApplication() as ForYouRootApplication

    internal val feed
        get() = application.feed

    protected val input
        get() = tag("message_input")

    protected val send
        get() = desc(str(UiR.string.composer_send))

    protected val back
        get() = desc(str(UiR.string.okou_back))

    protected val optionsButton
        get() = tag("chat-options-button")

    @After fun close() = application.close(compose)

    protected fun openFeed(expectedTitle: String = FIRST_SUGGESTION_TITLE) {
        application.releaseSummary.countDown()
        compose.waitUntil(10_000) { tag("for_you_entry").fetchSemanticsNodeOrNull() != null }
        tag("for_you_entry").clickAndExpect { awaitCardTitle(expectedTitle) }
    }

    /**
     * Waits for the front card's [title]. In a very short window at a large text size the source
     * chip above the title can fill the card's visible part, so the card scrolls to its title.
     */
    protected fun awaitCardTitle(title: String) {
        val node = text(title)
        compose.waitUntil(10_000) { node.fetchSemanticsNodeOrNull() != null }
        if (!node.isDisplayed()) node.performScrollTo()
        node.assertIsDisplayed()
    }

    /** The dock's capsule under a suggestion, which opens the direction editor. */
    protected val dockWrite
        get() = tag("for_you_direction")

    /** The dock's ✕ under a suggestion, which opens Dismiss with its reasons. */
    protected val dockDismiss
        get() = tag("for_you_dismiss")

    /** The front card's source chip, read as "View source", with the chat's name once known. */
    protected val sourceChip
        get() =
            compose.onNodeWithContentDescription(
                label(ForYouR.string.for_you_source),
                substring = true,
            )

    /** Settles the front suggestion with Later from Dismiss, which brings the next card forward. */
    protected fun handleLater() {
        dockDismiss.performClick()
        text(label(ForYouR.string.for_you_later)).scrollAndClick()
    }

    protected fun tapBesideCard() {
        // Between the header and the card, clear of the card's own surface.
        val title = tag("for_you_card_title").fetchSemanticsNode().boundsInRoot
        val beside = Offset(title.left, title.top - with(compose.density) { 32.dp.toPx() })
        compose.onRoot().performTouchInput { click(beside) }
    }

    /** Back puts the input away once the keyboard is down. */
    protected fun closeDirection() {
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        tag("message_input").assertDoesNotExist()
        dockWrite.assertIsDisplayed()
    }

    /** A direction for an existing chat names it; one that starts a new chat says nothing. */
    protected fun openDirectionEditor(destination: String? = "Personal chat") {
        dockWrite.performClick()
        if (destination != null) awaitDestination(destination)
        else {
            compose.waitUntil(10_000) { input.fetchSemanticsNodeOrNull() != null }
            tag("composer_destination").assertDoesNotExist()
        }
    }

    protected fun awaitDestination(name: String) {
        val label =
            str(
                ComposerR.string.composer_project_destination,
                str(ForYouR.string.for_you_note),
                name,
            )
        awaitDescription(label).assertIsDisplayed()
        tag("composer_destination")
            .assertIsDisplayed()
            .assertHasNoClickAction()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility))
    }

    protected fun awaitText(text: String) {
        awaitLabel(text).assertIsDisplayed()
    }

    // The card's source chip names the same chat while the conversation takes its place.
    protected fun awaitConversation(title: String) {
        val heading =
            node(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.waitUntil(10_000) { tag("conversation").isDisplayed() && heading.isDisplayed() }
    }

    protected fun SemanticsNodeInteraction.fetchSemanticsNodeOrNull() =
        try {
            fetchSemanticsNode()
        } catch (_: AssertionError) {
            null
        }

    protected fun assertNoSnackbar() {
        val matcher =
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        unmergedNode(matcher).assertDoesNotExist()
    }

    protected fun SemanticsNodeInteraction.awaitStateDescription(description: String) =
        compose.waitUntil(10_000) {
            fetchSemanticsNodeOrNull()?.config?.getOrElse(SemanticsProperties.StateDescription) {
                ""
            } == description
        }

    protected fun forYouModelOrNull(): ForYouModel? =
        compose.activity.sessionModel().uiState.value.ready?.forYou

    protected fun forYouModel(): ForYouModel = checkNotNull(forYouModelOrNull())

    protected fun reloadFeed() = compose.runOnIdle { forYouModel().also { it.reloadCards() } }

    protected fun waitUntilMainIdle(idleMillis: Long = 0, condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            val mainLooper = shadowOf(Looper.getMainLooper())
            if (idleMillis > 0) mainLooper.idleFor(idleMillis, TimeUnit.MILLISECONDS)
            else mainLooper.idle()
            condition()
        }

    protected fun JsonObject.parts() =
        getValue("userMessage").jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

    protected fun label(id: Int, vararg args: Any) = str(id, *args)
}
