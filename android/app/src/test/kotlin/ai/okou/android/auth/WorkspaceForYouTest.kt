package ai.okou.android.auth

import ai.okou.android.ChatListApiFixture
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ForYouCards
import ai.okou.android.chat.ChatChanges
import ai.okou.android.foryou.ForYouService
import ai.okou.android.settings.ProactiveSetting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class WorkspaceForYouTest : SessionModelTestFixture() {
    @Test
    fun cachedFeedWaitsForVerificationAndFiltersUpdatesByVisibility() {
        val verification = CompletableDeferred<Unit>()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        ChatListApiFixture().use { api ->
            val feed = Feed(api.service.forYou)
            check(auth, configure = { it.forYou = feed }) { session, resources ->
                runCurrent()
                val cached = session.uiState.value.opening as OpeningWorkspace.Cached
                val model = checkNotNull(cached.forYou)
                model.foreground(true)
                model.visible(true)
                runCurrent()
                feed.assertReads(0, 0)

                verification.complete(Unit)
                runCurrent()
                val ready = session.readyWorkspace()
                assertSame(model, ready.forYou)
                feed.assertReads(1, 1)
                assertEquals(1L, model.state.value.unreadCount)
                assertNotNull(model.state.value.cards)

                model.visible(false)
                ready.chats.updates.foreground(true)
                runCurrent()
                val realtime = resources.single().realtime
                assertEquals(1, realtime.opened.get())
                feed.assertReads(2, 1)

                realtime.invalidate(ChatChanges(forYou = true))
                runCurrent()
                feed.assertReads(3, 1)
                assertEquals(3L, model.state.value.unreadCount)

                model.visible(true)
                runCurrent()
                feed.assertReads(3, 2)
                realtime.invalidate(ChatChanges(list = true, indicators = true))
                runCurrent()
                feed.assertReads(3, 2)

                realtime.invalidate(ChatChanges(resync = true))
                runCurrent()
                feed.assertReads(4, 3)

                realtime.invalidate(ChatChanges(forYou = true, resync = true))
                runCurrent()
                feed.assertReads(5, 4)

                model.foreground(false)
                realtime.invalidate(ChatChanges(forYou = true))
                runCurrent()
                feed.assertReads(5, 4)
                model.foreground(true)
                runCurrent()
                feed.assertReads(6, 5)
            }
        }
    }

    @Test
    fun onlyConfirmedSourceEditsRefreshTheWorkspaceFeed() {
        ChatListApiFixture().use { api ->
            val sources = ProactiveSettingsApiFixture(api)
            val feed = Feed(api.service.forYou)
            check(
                memberAuth(),
                configure = {
                    it.proactivePreferences = api.service.proactivePreferences
                    if (it.identity.workspaceId == "org-a") it.forYou = feed
                },
            ) { session, resources ->
                runCurrent()
                val first = session.readyWorkspace()
                val model = checkNotNull(first.forYou)
                model.foreground(true)
                val offers = checkNotNull(first.settings.proactive)[ProactiveSetting.Offers]
                offers.show()
                offers.state.first { it.confirmed?.enabled == true }
                feed.assertReads(1, 0)

                sources.sourceWriteStatus = 400
                offers.choose(false)
                offers.state.first { it.choice == null }
                runCurrent()
                assertEquals(listOf(ProactiveSetting.Offers to false), sources.writes)
                assertTrue(sources.offers)
                feed.assertReads(1, 0)

                sources.sourceWriteStatus = 200
                offers.choose(false)
                offers.state.first { it.confirmed?.enabled == false }
                runCurrent()
                feed.assertReads(2, 0)
                assertEquals(2L, model.state.value.unreadCount)

                session.chooseWorkspace("org-b", session.uiState.value.generation)
                runCurrent()
                val second = session.readyWorkspace()
                assertEquals("org-b", second.identity.workspaceId)
                assertNull(second.forYou)
                val next = checkNotNull(second.settings.proactive)[ProactiveSetting.Offers]
                next.show()
                next.state.first { it.confirmed?.enabled == false }
                next.choose(true)
                next.state.first { it.confirmed?.enabled == true }
                second.chats.updates.foreground(true)
                runCurrent()
                resources.last().realtime.invalidate(ChatChanges(forYou = true))
                runCurrent()
                feed.assertReads(2, 0)
            }
        }
    }

    @Test
    fun retiredWorkspaceSignalsCannotRefreshTheReplacement() {
        ChatListApiFixture().use { api ->
            val first = Feed(api.service.forYou)
            val second = Feed(api.service.forYou)
            check(
                configure = {
                    it.forYou = if (it.identity.workspaceId == "org-a") first else second
                },
            ) { session, resources ->
                runCurrent()
                val previous = session.readyWorkspace()
                val oldRealtime = resources.single().realtime
                previous.chats.updates.foreground(true)
                runCurrent()
                val oldFeed = checkNotNull(previous.forYou)
                oldFeed.foreground(true)
                runCurrent()
                first.assertReads(1, 0)

                session.chooseWorkspace("org-b", session.uiState.value.generation)
                runCurrent()
                val current = session.readyWorkspace()
                current.chats.updates.foreground(true)
                runCurrent()
                checkNotNull(current.forYou).foreground(true)
                runCurrent()
                oldRealtime.invalidate(ChatChanges(forYou = true))
                oldFeed.refresh()
                runCurrent()
                first.assertReads(1, 0)
                second.assertReads(1, 0)
                resources.last().realtime.invalidate(ChatChanges(forYou = true))
                runCurrent()
                second.assertReads(2, 0)
            }
        }
    }

    private class Feed(service: ForYouService) : ForYouService by service {
        private var summaries = 0
        private var decks = 0

        override suspend fun unreadCount() = (++summaries).toLong()

        override suspend fun cards(): ForYouCards {
            decks++
            return ForYouCards(emptyList())
        }

        fun assertReads(summary: Int, deck: Int) {
            assertEquals("Summary reads", summary, summaries)
            assertEquals("Deck reads", deck, decks)
        }
    }
}
