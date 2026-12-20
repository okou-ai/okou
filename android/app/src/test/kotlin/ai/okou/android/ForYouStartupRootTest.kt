package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.foryou.ForYouService
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

open class ForYouStartupApplication : FreshWorkspaceAccessApplication() {
    internal val feed = ForYouApiFixture()
    internal val cardsRequested = CompletableDeferred<Unit>()
    internal val cardsResponse = CompletableDeferred<Unit>()

    override fun onCreate() {
        forYouService =
            object : ForYouService by feed.service {
                override suspend fun cards() = run {
                    cardsRequested.complete(Unit)
                    cardsResponse.await()
                    feed.service.cards()
                }
            }
        super.onCreate()
    }
}

open class EmptyForYouStartupApplication : ForYouStartupApplication() {
    override val seedChats = false

    override fun onCreate() {
        projectResponse = CompletableDeferred()
        super.onCreate()
    }
}

class NetworkForYouStartupApplication : EmptyForYouStartupApplication() {
    override fun onCreate() {
        recordEdit(chatEventWire())
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ForYouStartupApplication::class,
)
class ForYouStartupRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app
        get() = compose.activity.application as ForYouStartupApplication

    private val entry
        get() = compose.onNodeWithTag("for_you_entry")

    @After
    fun close() {
        val application = app
        try {
            compose.activityRule.scenario.close()
        } finally {
            application.feed.use { runBlocking { application.chatCache.close() } }
        }
    }

    @Test
    fun cachedInboxOpensTheFeedSkeletonBeforeAccessVerification() {
        assertEntryAboveChat()
        entry.performClick()
        val loading = app.getString(R.string.for_you_loading)
        compose.waitUntilExactlyOneExists(hasContentDescription(loading), 10_000)
        compose.onNodeWithContentDescription(loading).assertIsDisplayed()
        assertTrue(!app.authorizationResponse.isCompleted && !app.cardsRequested.isCompleted)

        compose.runOnIdle { app.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { app.cardsRequested.isCompleted }
        compose.onNodeWithContentDescription(loading).assertIsDisplayed()
        compose.runOnIdle { app.cardsResponse.complete(Unit) }
        compose.waitUntilExactlyOneExists(hasText(FIRST_SUGGESTION_TITLE), 10_000)
        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h400dp")
    fun firstReadFailureRecoversByReopeningFromInbox() {
        app.feed.cardsFailureStatus = 400
        openFeedWithAccess()
        val heading = app.getString(R.string.for_you_read_failed)
        compose.waitUntilExactlyOneExists(hasText(heading), 10_000)
        val headingNode = compose.onNodeWithText(heading).assertIsDisplayed()
        val artwork = compose.onNodeWithTag("content-read-failure-illustration").assertIsDisplayed()
        val topBar = compose.onNodeWithText(app.getString(R.string.for_you)).assertIsDisplayed()
        val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
        val artBounds = artwork.getUnclippedBoundsInRoot()
        val headingBounds = headingNode.getUnclippedBoundsInRoot()
        val topBarBounds = topBar.getUnclippedBoundsInRoot()
        assertTrue(artBounds.top >= topBarBounds.bottom)
        assertTrue(headingBounds.bottom <= rootBounds.bottom)
        assertTrue(
            "Viewport layout places failure artwork with a 2:3 vertical split",
            artBounds.top - topBarBounds.bottom < rootBounds.bottom - headingBounds.bottom,
        )
        compose.onNodeWithText(app.getString(UiR.string.okou_retry)).assertDoesNotExist()

        compose.onNodeWithContentDescription(app.getString(UiR.string.okou_back)).performClick()
        entry.assertIsDisplayed().assertIsEnabled()
        app.feed.cardsFailureStatus = null
        entry.performClick()

        compose.waitUntilExactlyOneExists(hasText(FIRST_SUGGESTION_TITLE), 10_000)
        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertIsDisplayed()
        compose.onNodeWithText(heading).assertDoesNotExist()
    }

    @Test
    fun failedRefreshOnReentryKeepsTheSelectedCard() {
        openFeedWithAccess()
        compose.waitUntilExactlyOneExists(hasText(FIRST_SUGGESTION_TITLE), 10_000)
        compose.onNodeWithContentDescription(app.getString(R.string.for_you_next)).performClick()
        compose.waitUntilExactlyOneExists(hasText(NEXT_SUGGESTION_TITLE), 10_000)
        compose.onNodeWithContentDescription(app.getString(UiR.string.okou_back)).performClick()
        entry.assertIsDisplayed().assertIsEnabled()
        app.feed.cardsFailureStatus = 400
        entry.performClick()

        val message = app.getString(R.string.for_you_read_failed)
        compose.waitUntilExactlyOneExists(hasText(message), 10_000)
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText(NEXT_SUGGESTION_TITLE).assertIsDisplayed()
    }

    @Test
    fun busyCardActionShowsOverlayProgressIndicator() {
        openFeedWithAccess()
        compose.waitUntilExactlyOneExists(hasText(FIRST_SUGGESTION_TITLE), 10_000)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.feed.beforeFeedback = {
            started.countDown()
            release.await()
        }
        val progress =
            compose.onNodeWithContentDescription(app.getString(R.string.for_you_action_processing))
        progress.assertDoesNotExist()
        try {
            compose
                .onNodeWithText(app.getString(R.string.for_you_later))
                .performScrollTo()
                .performClick()
            compose.waitUntil(10_000) { started.count == 0L }
            compose.waitUntilExactlyOneExists(
                hasContentDescription(app.getString(R.string.for_you_action_processing)),
                10_000,
            )
            progress.assertIsDisplayed()
        } finally {
            release.countDown()
        }
        compose.waitUntilExactlyOneExists(hasText(NEXT_SUGGESTION_TITLE), 10_000)
        compose.mainClock.advanceTimeBy(300L)
        progress.assertDoesNotExist()
    }

    private fun openFeedWithAccess() {
        compose.waitUntilExactlyOneExists(hasTestTag("for_you_entry"), 10_000)
        entry.performClick()
        compose.runOnIdle {
            app.authorizationResponse.complete(Unit)
            app.cardsResponse.complete(Unit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun cachedEntryRemainsClickableDuringNetworkRefresh() {
        assertEntryAboveChat()
        compose.runOnIdle { app.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) { app.listRequested.isCompleted }
        assertEntryAboveChat()
        assertTrue(!app.listResponse.isCompleted && !app.preferencesResponse.isCompleted)
        entry.performClick()
        compose.waitUntil(10_000) { app.cardsRequested.isCompleted }
    }

    @Test
    fun deniedAccessRetiresTheOpenFeedBeforeItCanReadRecommendations() {
        assertEntryAboveChat()
        entry.performClick()
        val loading = app.getString(R.string.for_you_loading)
        compose.waitUntilExactlyOneExists(hasContentDescription(loading), 10_000)
        compose.runOnIdle {
            app.authorizationResponse.completeExceptionally(ApiFailure.Unauthenticated())
        }
        val removed = app.getString(R.string.auth_access_removed)
        compose.waitUntilExactlyOneExists(hasText(removed), 10_000)
        entry.assertDoesNotExist()
        compose.onNodeWithContentDescription(loading).assertDoesNotExist()
        assertTrue(!app.cardsRequested.isCompleted)
    }

    @Test
    @Config(application = NetworkForYouStartupApplication::class)
    fun firstNetworkRowsRevealTheEntryAtTheTopOfTheLoadingInbox() {
        awaitInitialListSkeleton()
        compose.runOnIdle { app.listResponse.complete(Unit) }
        assertEntryAboveChat()
        assertTrue(!app.preferencesResponse.isCompleted && !app.cardsRequested.isCompleted)
    }

    @Test
    @Config(application = EmptyForYouStartupApplication::class)
    fun emptyInboxKeepsTheEntryHiddenUntilProjectsConfirmEmptiness() {
        awaitInitialListSkeleton()
        compose.runOnIdle { app.listResponse.complete(Unit) }
        compose.waitUntil(10_000) {
            (sessionOpening() as? OpeningWorkspace.Authorized)?.chats?.uiState?.value?.source ==
                ChatListSource.Network
        }
        val empty = app.getString(R.string.chat_empty)
        entry.assertDoesNotExist()
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.runOnIdle { app.projectResponse.complete(Unit) }
        compose.waitUntilExactlyOneExists(hasText(empty), 10_000)
        entry.assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(empty).assertIsDisplayed()
    }

    private fun awaitInitialListSkeleton() {
        compose.runOnIdle { app.authorizationResponse.complete(Unit) }
        compose.waitUntil(10_000) {
            (sessionOpening() as? OpeningWorkspace.Authorized)?.chats?.uiState?.value?.listPhase ==
                ChatReadPhase.Loading
        }
        val loading = app.getString(R.string.chat_loading)
        compose.waitUntilExactlyOneExists(hasContentDescription(loading), 10_000)
        entry.assertDoesNotExist()
    }

    private fun assertEntryAboveChat() {
        val tag = "chat_$CHAT_PERSONAL"
        compose.waitUntilExactlyOneExists(hasTestTag(tag), 10_000)
        entry.assertIsDisplayed().assertIsEnabled()
        val chat = compose.onNodeWithTag(tag).assertIsDisplayed()
        assertTrue(entry.getUnclippedBoundsInRoot().top < chat.getUnclippedBoundsInRoot().top)
    }

    private fun sessionOpening() = compose.runOnIdle {
        ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.opening
    }
}
