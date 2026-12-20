package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceSession
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FeatureSwitchSettingsTest {
    @Test
    fun freshReentryIsSilentAndExpiredReentryDiffersFromForegroundRefresh() = runTest {
        withRelease { release ->
            val clock = TestTimeSource()
            val entered = CompletableDeferred<Unit>()
            var reads = 0
            withFeatureSwitches(
                clock = clock,
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                            if (++reads == 3) {
                                entered.complete(Unit)
                                release.await()
                            }
                            return api.service.labFeatureSwitches()
                        }
                    }
                },
            ) { _, fixture, model ->
                model.hide()
                fixture.labReadStatus = 400
                model.show()
                runCurrent()
                assertNotNull(model.state.value.catalog.value)
                assertFalse(model.state.value.catalog.refreshing)
                model.state.first { it.catalog.unavailable }
                clock += 11.minutes
                assertNotNull(model.state.value.catalog.value)
                model.setForeground(false)
                model.setForeground(true)
                entered.await()
                assertTrue(model.state.value.catalog.refreshing)
                assertNotNull(model.state.value.catalog.value)
                release.complete(Unit)
                model.state.first { it.catalog.unavailable }
                assertNotNull(model.state.value.catalog.value)
                model.hide()
                model.show()
                assertNull(model.state.value.catalog.value)
                model.state.first { it.catalog.initialFailure }
                model.hide()
            }
        }
    }

    @Test
    fun lazyCatalogAndSingleKeyPatchPreserveOtherServerValues() = runTest {
        val effective = mutableListOf<Map<String, Boolean>>()
        withFeatureSwitches(
            enabled = listOf("_debug", "remoteDevices"),
            onFailure = { throw it },
            effective = effective,
            loadInitial = false,
        ) { api, fixture, model ->
            runCurrent()
            assertEquals(0, fixture.labReads.get())
            model.show()
            model.state.first { it.catalog.value != null }
            model.toggle("futureFeature", true)
            val confirmed =
                model.state.first { it.pending == null && it.hasSwitch("futureFeature", true) }
            assertTrue(confirmed.switchEnabled("_debug"))
            assertTrue(
                api.service
                    .featureSwitches()
                    .enabled
                    .containsAll(listOf("futureFeature", "_debug", "remoteDevices")),
            )
            assertEquals(listOf(mapOf("futureFeature" to true)), fixture.featureWrites.toList())
            assertTrue(effective.last()["_debug"] == true)
        }
    }

    @Test
    fun overlappingMutationsAreRejectedAndSubmittedWriteSurvivesPageClosure() = runTest {
        withRelease { release ->
            val entered = CompletableDeferred<Unit>()
            withFeatureSwitches(
                onFailure = { throw it },
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun updateFeatureSwitches(
                            switches: Map<String, Boolean>,
                        ): EffectiveFeatureSwitches {
                            entered.complete(Unit)
                            release.await()
                            return api.service.updateFeatureSwitches(switches)
                        }
                    }
                },
            ) { api, fixture, model ->
                model.toggle("futureFeature", true)
                entered.await()
                model.toggle("remoteDevices", true)
                model.resetAll()
                model.hide()
                release.complete(Unit)
                model.state.first { it.pending == null }
                assertEquals(listOf(mapOf("futureFeature" to true)), fixture.featureWrites.toList())
                assertEquals(0, fixture.featureResets.get())
                assertTrue("futureFeature" in api.service.featureSwitches().enabled)
            }
        }
    }

    @Test
    fun confirmedWriteSurvivesFailedMetadataRefresh() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        withFeatureSwitches(notices = notices) { _, fixture, model ->
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            val failedRefresh = model.state.first { it.catalog.unavailable }
            assertNull(failedRefresh.pending)
            assertTrue(failedRefresh.switchEnabled("futureFeature"))
            assertTrue(SettingsNotice.FeatureSwitchRefreshFailed in notices)
            assertFalse(SettingsNotice.FeatureSwitchSaveFailed in notices)
        }
    }

    @Test
    fun unknownToggleSettlesImmediatelyAndNormalEntryRefreshCanShowTheCommittedValue() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        withFeatureSwitches(notices = notices) { _, fixture, model ->
            fixture.featureWriteStatus = 500
            fixture.applyFeatureSwitchBeforeError = true
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertFalse(failed.switchEnabled("futureFeature"))
            assertEquals(1, fixture.labReads.get())
            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)

            fixture.labReadStatus = 200
            model.hide()
            model.show()
            model.state.first { it.hasSwitch("futureFeature", true) }
            assertEquals(1, fixture.featureWrites.size)
        }
    }

    @Test
    fun lostResetReceiptSettlesAgainstTheConfirmedCatalogUntilForegroundRefresh() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        withFeatureSwitches(
            enabled = listOf("_debug", "futureFeature"),
            notices = notices,
            serviceFactory = { api ->
                object : WorkspaceSession by api.service {
                    override suspend fun resetFeatureSwitches(): Nothing {
                        api.service.resetFeatureSwitches()
                        throw ApiFailure.Network(SocketTimeoutException("response lost"))
                    }
                }
            },
        ) { _, fixture, model ->
            fixture.labReadStatus = 400
            model.resetAll()
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertTrue(failed.switchEnabled("futureFeature"))
            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)
            assertEquals(1, fixture.labReads.get())

            fixture.labReadStatus = 200
            model.setForeground(false)
            model.setForeground(true)
            model.state.first { it.hasSwitch("futureFeature", false) }
            assertEquals(1, fixture.featureResets.get())
        }
    }

    @Test
    fun rejectedWriteRestoresConfirmedStateAndResetUsesServerDefaults() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        val effective = mutableListOf<Map<String, Boolean>>()
        withFeatureSwitches(
            enabled = listOf("_debug", "futureFeature"),
            notices = notices,
            effective = effective,
        ) { api, fixture, model ->
            fixture.featureWriteStatus = 400
            model.toggle("futureFeature", false)
            model.state.first {
                it.pending == null && SettingsNotice.FeatureSwitchSaveFailed in notices
            }
            assertTrue(model.state.value.switchEnabled("futureFeature"))
            fixture.featureWriteStatus = 200
            model.resetAll()
            val reset = model.state.first { it.pending == null && it.hasSwitch("_debug", false) }
            assertFalse(reset.switchEnabled("futureFeature"))
            assertEquals(listOf("remoteDevices"), api.service.featureSwitches().enabled)
            assertEquals(false, effective.last()["_debug"])
        }
    }

    @Test
    fun retiredOwnerCannotPublishLateCatalog() = runTest {
        withRelease { release ->
            var authorized = true
            val entered = CompletableDeferred<Unit>()
            val effective = mutableListOf<Map<String, Boolean>>()
            withFeatureSwitches(
                authorized = { authorized },
                effective = effective,
                loadInitial = false,
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                            val response = api.service.labFeatureSwitches()
                            entered.complete(Unit)
                            release.await()
                            return response
                        }
                    }
                },
            ) { _, _, model ->
                model.show()
                entered.await()
                authorized = false
                release.complete(Unit)
                runCurrent()
                assertNull(model.state.value.catalog.value)
                assertTrue(effective.isEmpty())
            }
        }
    }

    @Test
    fun retiredOwnerCannotApplyAWriteThatTheServerCompleted() = runTest {
        withRelease { release ->
            var authorized = true
            val entered = CompletableDeferred<Unit>()
            val effective = mutableListOf<Map<String, Boolean>>()
            withFeatureSwitches(
                authorized = { authorized },
                effective = effective,
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun updateFeatureSwitches(
                            switches: Map<String, Boolean>,
                        ): EffectiveFeatureSwitches {
                            val response = api.service.updateFeatureSwitches(switches)
                            entered.complete(Unit)
                            release.await()
                            return response
                        }
                    }
                },
            ) { api, _, model ->
                model.toggle("futureFeature", true)
                entered.await()
                authorized = false
                release.complete(Unit)
                runCurrent()
                assertFalse(model.state.value.switchEnabled("futureFeature"))
                assertFalse(effective.last().getValue("futureFeature"))
                assertTrue("futureFeature" in api.service.featureSwitches().enabled)
            }
        }
    }

    @Test
    fun write403EvictsCatalogAndPreventsStaleReentryRetention() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        withFeatureSwitches(
            enabled = listOf("_debug", "futureFeature"),
            notices = notices,
        ) { _, fixture, model ->
            fixture.featureWriteStatus = 403
            model.toggle("futureFeature", false)
            val evicted =
                model.state.first {
                    it.pending == null && SettingsNotice.FeatureSwitchSaveFailed in notices
                }
            assertNull(evicted.catalog.value)
            assertTrue(evicted.catalog.unavailable)
            assertEquals(1, fixture.labReads.get())
        }
    }

    private suspend fun withRelease(block: suspend (CompletableDeferred<Unit>) -> Unit) {
        val release = CompletableDeferred<Unit>()
        try {
            block(release)
        } finally {
            release.complete(Unit)
        }
    }

    private suspend fun TestScope.withFeatureSwitches(
        enabled: List<String>? = null,
        authorized: () -> Boolean = { true },
        onFailure: (Throwable) -> Unit = {},
        notices: MutableList<SettingsNotice> = mutableListOf(),
        effective: MutableList<Map<String, Boolean>> = mutableListOf(),
        clock: TestTimeSource = TestTimeSource(),
        loadInitial: Boolean = true,
        serviceFactory: (ChatListApiFixture) -> WorkspaceSession = { it.service },
        block: suspend (ChatListApiFixture, SettingsApiFixture, FeatureSwitchSettings) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            if (enabled != null) fixture.enabledFeatureSwitches = enabled
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    serviceFactory(api),
                    authorized,
                    onFailure,
                    notices::add,
                    effective::add,
                    clock,
                )
            if (loadInitial) {
                model.show()
                model.state.first { it.catalog.value != null }
            }
            block(api, fixture, model)
        }
    }

    private fun FeatureSwitchState.switchEnabled(key: String): Boolean =
        catalog.value!!.items.first { it.key == key }.enabled

    private fun FeatureSwitchState.hasSwitch(key: String, enabled: Boolean): Boolean =
        catalog.value?.items?.any { it.key == key && it.enabled == enabled } == true
}
