package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.auth.WorkspaceIdentity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ForYouSourceSettingsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun openingSharesTheSourceReadAndAppliesTheServerDefaults() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = ProactiveSettingsApiFixture(api)
            val model = model(api)
            assertTrue(fixture.reads.isEmpty())
            model.show()

            for (source in sources) model[source].awaitConfirmed(true)
            model.suggestions.awaitConfirmed(false)
            model.morningBrief.awaitConfirmed(false)
            assertEquals(1, fixture.reads.count { it == "feed-sources" })
        }
    }

    @Test
    fun firstReadExhaustionLeavesTheSourcesUnknownUntilReopen() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = ProactiveSettingsApiFixture(api).apply { sourcesReadStatus = 429 }
            val model = model(api)
            model.show()

            for (source in sources) {
                val state = model[source].state.first { it.readFailed }
                assertNull(state.enabled)
                assertFalse(state.canChoose)
                assertNull(state.initialReadStartedAt)
            }
            model.morningBrief.awaitConfirmed(false)
            assertEquals(3, fixture.reads.count { it == "feed-sources" })

            fixture.sourcesReadStatus = 200
            model.leaveSettings()
            model.show()
            for (source in sources) model[source].awaitConfirmed(true)
        }
    }

    @Test
    fun coalescesOneSourceAndIgnoresSiblingValuesInTheLatePatchResponse() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = ProactiveSettingsApiFixture(api)
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.beforeSourceWriteResponse = {
                if (it == ProactiveSetting.WhatsNew) {
                    held.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            val model = model(api)
            val whatsNew = model[ProactiveSetting.WhatsNew]
            val offers = model[ProactiveSetting.Offers]
            val systemUpdates = model[ProactiveSetting.SystemUpdates]
            try {
                model.show()
                whatsNew.awaitConfirmed(true)
                offers.awaitConfirmed(true)
                systemUpdates.awaitConfirmed(true)
                model.suggestions.awaitConfirmed(false)
                model.morningBrief.awaitConfirmed(false)

                whatsNew.choose(false)
                assertEquals(false, whatsNew.state.value.enabled)
                withContext(Dispatchers.IO) { assertTrue(held.await(10, TimeUnit.SECONDS)) }
                whatsNew.choose(true)
                whatsNew.choose(false)
                whatsNew.choose(true)
                assertEquals(true, whatsNew.state.value.pending)

                offers.choose(false)
                offers.awaitConfirmed(false)
                systemUpdates.choose(false)
                systemUpdates.awaitConfirmed(false)
                model.suggestions.choose(true)
                val suggestions = model.suggestions.awaitConfirmed(true)
                assertEquals(true, suggestions.confirmed?.cardsEnabled)
                model.morningBrief.choose(true)
                model.morningBrief.awaitConfirmed(true)

                release.countDown()
                whatsNew.awaitConfirmed(true)
                assertEquals(false, offers.state.value.enabled)
                assertEquals(false, systemUpdates.state.value.enabled)
                assertEquals(true, model.suggestions.state.value.enabled)
                assertEquals(
                    listOf(
                        ProactiveSetting.WhatsNew to false,
                        ProactiveSetting.Offers to false,
                        ProactiveSetting.SystemUpdates to false,
                        ProactiveSetting.Suggestions to true,
                        ProactiveSetting.MorningBrief to true,
                        ProactiveSetting.WhatsNew to true,
                    ),
                    fixture.writes,
                )
                assertTrue(fixture.cardsEnabled)
                assertFalse(fixture.offers)
                assertFalse(fixture.systemUpdates)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun rejectionAndRetryExhaustionRestoreOnlyTheAffectedSwitches() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = ProactiveSettingsApiFixture(api).apply { sourceWriteStatus = 400 }
            val notices = MutableStateFlow<List<SettingsNotice>>(emptyList())
            val model = model(api) { notices.value += it }
            model.show()
            for (source in sources) model[source].awaitConfirmed(true)

            model[ProactiveSetting.Offers].choose(false)
            notices.first { it.isNotEmpty() }
            assertEquals(true, model[ProactiveSetting.Offers].state.value.enabled)
            assertEquals(true, model[ProactiveSetting.SystemUpdates].state.value.enabled)

            fixture.sourceWriteStatus = 429
            model[ProactiveSetting.SystemUpdates].choose(false)
            assertEquals(
                listOf(SettingsNotice.OffersSaveFailed, SettingsNotice.SystemUpdatesSaveFailed),
                notices.first { it.size == 2 },
            )
            assertEquals(true, model[ProactiveSetting.SystemUpdates].state.value.enabled)
            assertEquals(true, model[ProactiveSetting.WhatsNew].state.value.enabled)
            assertEquals(
                listOf(ProactiveSetting.Offers to false) +
                    List(3) { ProactiveSetting.SystemUpdates to false },
                fixture.writes,
            )
        }
    }

    @Test
    fun aLostResponseRollsBackAndTheNextReadReconcilesTheCommittedSource() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = ProactiveSettingsApiFixture(api).apply { loseSourceWriteResponse = true }
            val notices = MutableStateFlow<List<SettingsNotice>>(emptyList())
            val model = model(api) { notices.value += it }
            model.show()
            val whatsNew = model[ProactiveSetting.WhatsNew]
            whatsNew.awaitConfirmed(true)
            whatsNew.choose(false)

            assertEquals(
                listOf(SettingsNotice.WhatsNewSaveFailed),
                notices.first { it.isNotEmpty() },
            )
            assertEquals(true, whatsNew.state.value.enabled)
            assertEquals(listOf(ProactiveSetting.WhatsNew to false), fixture.writes)
            assertFalse(fixture.whatsNew)
            model.refresh()
            whatsNew.awaitConfirmed(false)
            assertEquals(listOf(SettingsNotice.WhatsNewSaveFailed), notices.value)
        }
    }

    @Test
    fun aHeldPreWriteReadCannotReplaceTheConfirmation() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = ProactiveSettingsApiFixture(api)
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val model = model(api)
            val offers = model[ProactiveSetting.Offers]
            try {
                model.show()
                for (source in sources) model[source].awaitConfirmed(true)
                model.suggestions.awaitConfirmed(false)
                fixture.beforeSourcesReadResponse = {
                    held.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                fixture.systemUpdates = false
                model.refresh()
                withContext(Dispatchers.IO) { assertTrue(held.await(10, TimeUnit.SECONDS)) }
                offers.choose(false)
                offers.awaitConfirmed(false)
                release.countDown()
                model[ProactiveSetting.SystemUpdates].awaitConfirmed(false)
                assertEquals(false, offers.state.value.enabled)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun confirmedCacheReopensWhileReadingAndIsIsolatedByMemberAndWorkspace() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = ProactiveSettingsApiFixture(api).apply { offers = false }
            val file = temporary.newFolder().resolve("settings.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
            val original = model(api, cache)
            original.show()
            original[ProactiveSetting.Offers].awaitConfirmed(false)
            original.leaveSettings()

            val held = CountDownLatch(3)
            val release = CountDownLatch(1)
            fixture.offers = true
            fixture.beforeSourcesReadResponse = {
                held.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            val reopened = model(api, cache)
            val otherWorkspace = model(api, cache, api.identity.copy(workspaceId = "other"))
            val otherMember = model(api, cache, api.identity.copy(userId = "other"))
            try {
                reopened.show()
                otherWorkspace.show()
                otherMember.show()
                withContext(Dispatchers.IO) { assertTrue(held.await(10, TimeUnit.SECONDS)) }
                val offers = reopened[ProactiveSetting.Offers]
                offers.awaitConfirmed(false)
                assertTrue(offers.state.value.canChoose)
                assertNull(otherWorkspace[ProactiveSetting.Offers].state.value.enabled)
                assertNull(otherMember[ProactiveSetting.Offers].state.value.enabled)

                release.countDown()
                offers.awaitConfirmed(true)
                otherWorkspace[ProactiveSetting.Offers].awaitConfirmed(true)
                otherMember[ProactiveSetting.Offers].awaitConfirmed(true)
            } finally {
                release.countDown()
            }
        }
    }

    private suspend fun ProactiveSettingOwner.awaitConfirmed(enabled: Boolean) = state.first {
        it.choice == null && it.confirmed?.matches(enabled) == true
    }

    private fun TestScope.model(
        api: ChatListApiFixture,
        cache: WorkspaceSettingsCache? = null,
        identity: WorkspaceIdentity = api.identity,
        notice: (SettingsNotice) -> Unit = {},
    ) =
        ProactiveSettingsModel(
            backgroundScope,
            api.service.proactivePreferences,
            identity,
            cache,
            authorized = { true },
            onSessionFailure = {},
            notice = notice,
        )

    private val sources =
        listOf(ProactiveSetting.WhatsNew, ProactiveSetting.Offers, ProactiveSetting.SystemUpdates)
}
