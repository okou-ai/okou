package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.FeatureSwitches
import ai.okou.android.api.generated.LabFeatureSwitches
import ai.okou.android.auth.WorkspaceSession
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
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
        val release = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                val clock = TestTimeSource()
                val entered = CompletableDeferred<Unit>()
                var reads = 0
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitches {
                            if (++reads == 3) {
                                entered.complete(Unit)
                                release.await()
                            }
                            return api.service.labFeatureSwitches()
                        }
                    }
                val model =
                    FeatureSwitchSettings(backgroundScope, service, { true }, {}, {}, {}, clock)
                model.show()
                model.state.first { it.catalog.value != null }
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
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun lazyCatalogAndSingleKeyPatchPreserveOtherServerValues() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            fixture.enabledFeatureSwitches = listOf("_debug", "remoteDevices")
            val effective = mutableListOf<Map<String, Boolean>>()
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    { throw it },
                    {},
                    effective::add,
                    clock = TestTimeSource(),
                )
            runCurrent()
            assertEquals(0, fixture.labReads.get())
            model.show()
            model.state.first { it.catalog.value != null }
            model.toggle("futureFeature", true)
            val confirmed =
                model.state.first {
                    it.pending == null &&
                        it.catalog.value?.items?.any { row ->
                            row.key == "futureFeature" && row.enabled
                        } == true
                }
            assertTrue(confirmed.catalog.value!!.items.first { it.key == "_debug" }.enabled)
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
        val release = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                val entered = CompletableDeferred<Unit>()
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun updateFeatureSwitches(
                            switches: Map<String, Boolean>,
                        ): FeatureSwitches {
                            entered.complete(Unit)
                            release.await()
                            return api.service.updateFeatureSwitches(switches)
                        }
                    }
                val model =
                    FeatureSwitchSettings(
                        backgroundScope,
                        service,
                        { true },
                        { throw it },
                        {},
                        {},
                        clock = TestTimeSource(),
                    )
                model.show()
                model.state.first { it.catalog.value != null }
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
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun confirmedWriteSurvivesFailedMetadataRefresh() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val notices = mutableListOf<SettingsNotice>()
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    {},
                    notices::add,
                    {},
                    clock = TestTimeSource(),
                )
            model.show()
            model.state.first { it.catalog.value != null }
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            val failedRefresh = model.state.first { it.catalog.unavailable }
            assertNull(failedRefresh.pending)
            assertTrue(
                failedRefresh.catalog.value!!.items.first { it.key == "futureFeature" }.enabled,
            )
            assertTrue(SettingsNotice.FeatureSwitchRefreshFailed in notices)
            assertFalse(SettingsNotice.FeatureSwitchSaveFailed in notices)
        }
    }

    @Test
    fun unknownToggleSettlesImmediatelyAndNormalEntryRefreshCanShowTheCommittedValue() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val notices = mutableListOf<SettingsNotice>()
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    {},
                    notices::add,
                    {},
                    clock = TestTimeSource(),
                )
            model.show()
            model.state.first { it.catalog.value != null }
            fixture.featureWriteStatus = 500
            fixture.applyFeatureSwitchBeforeError = true
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertFalse(failed.catalog.value!!.items.first { it.key == "futureFeature" }.enabled)
            assertEquals(1, fixture.labReads.get())
            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)

            fixture.labReadStatus = 200
            model.hide()
            model.show()
            model.state.first { state ->
                state.catalog.value?.items?.any { it.key == "futureFeature" && it.enabled } == true
            }
            assertEquals(1, fixture.featureWrites.size)
        }
    }

    @Test
    fun knownUnexecutedWritesUseTheBoundedBudgetAndThenClearPending() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val writes = mutableListOf<Pair<Long, Map<String, Boolean>>>()
            val notices = mutableListOf<SettingsNotice>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun updateFeatureSwitches(
                        switches: Map<String, Boolean>,
                    ): FeatureSwitches {
                        writes += currentTime to switches
                        if (writes.size == 1) throw ApiFailure.Network(ConnectException("offline"))
                        throw ApiFailure.Http(429, null, null, retryAfterSeconds = 7)
                    }
                }
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    service,
                    { true },
                    {},
                    notices::add,
                    {},
                    clock = TestTimeSource(),
                )
            model.show()
            val confirmed = model.state.first { it.catalog.value != null }.catalog.value
            val started = currentTime
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            runCurrent()
            assertNotNull(model.state.value.pending)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(listOf(started, started + 3_000), writes.map { it.first })
            advanceTimeBy(6_999)
            runCurrent()
            assertEquals(2, writes.size)
            assertNotNull(model.state.value.pending)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(
                listOf(started, started + 3_000, started + 10_000),
                writes.map { it.first },
            )
            assertTrue(writes.all { it.second == mapOf("futureFeature" to true) })
            assertNull(model.state.value.pending)
            assertEquals(confirmed, model.state.value.catalog.value)
            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)
            assertEquals(1, fixture.labReads.get())
            model.hide()
        }
    }

    @Test
    fun lostResetReceiptSettlesAgainstTheConfirmedCatalogUntilForegroundRefresh() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            fixture.enabledFeatureSwitches = listOf("_debug", "futureFeature")
            val notices = mutableListOf<SettingsNotice>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun resetFeatureSwitches(): Nothing {
                        api.service.resetFeatureSwitches()
                        throw ApiFailure.Network(SocketTimeoutException("response lost"))
                    }
                }
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    service,
                    { true },
                    {},
                    notices::add,
                    {},
                    clock = TestTimeSource(),
                )
            model.show()
            model.state.first { it.catalog.value != null }
            fixture.labReadStatus = 400
            model.resetAll()
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertTrue(failed.catalog.value!!.items.first { it.key == "futureFeature" }.enabled)
            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)
            assertEquals(1, fixture.labReads.get())

            fixture.labReadStatus = 200
            model.setForeground(false)
            model.setForeground(true)
            model.state.first { state ->
                state.catalog.value?.items?.any { it.key == "futureFeature" && !it.enabled } == true
            }
            assertEquals(1, fixture.featureResets.get())
        }
    }

    @Test
    fun rejectedWriteRestoresConfirmedStateAndResetUsesServerDefaults() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            fixture.enabledFeatureSwitches = listOf("_debug", "futureFeature")
            val notices = mutableListOf<SettingsNotice>()
            val effective = mutableListOf<Map<String, Boolean>>()
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    {},
                    notices::add,
                    effective::add,
                    clock = TestTimeSource(),
                )
            model.show()
            model.state.first { it.catalog.value != null }
            fixture.featureWriteStatus = 403
            model.toggle("futureFeature", false)
            model.state.first {
                it.pending == null && SettingsNotice.FeatureSwitchSaveFailed in notices
            }
            assertTrue(
                model.state.value.catalog.value!!.items.first { it.key == "futureFeature" }.enabled,
            )
            fixture.featureWriteStatus = 200
            model.resetAll()
            val reset =
                model.state.first {
                    it.pending == null &&
                        it.catalog.value?.items?.first { row -> row.key == "_debug" }?.enabled ==
                            false
                }
            assertFalse(reset.catalog.value!!.items.first { it.key == "futureFeature" }.enabled)
            assertEquals(listOf("remoteDevices"), api.service.featureSwitches().enabled)
            assertEquals(false, effective.last()["_debug"])
        }
    }

    @Test
    fun retiredOwnerCannotPublishLateCatalog() = runTest {
        val release = CompletableDeferred<Unit>()
        var authorized = true
        try {
            ChatListApiFixture().use { api ->
                SettingsApiFixture(api)
                val entered = CompletableDeferred<Unit>()
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitches {
                            val response = api.service.labFeatureSwitches()
                            entered.complete(Unit)
                            release.await()
                            return response
                        }
                    }
                val effective = mutableListOf<Map<String, Boolean>>()
                val model =
                    FeatureSwitchSettings(
                        backgroundScope,
                        service,
                        { authorized },
                        {},
                        {},
                        effective::add,
                        clock = TestTimeSource(),
                    )
                model.show()
                entered.await()
                authorized = false
                release.complete(Unit)
                runCurrent()
                assertNull(model.state.value.catalog.value)
                assertTrue(effective.isEmpty())
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun retiredOwnerCannotApplyAWriteThatTheServerCompleted() = runTest {
        val release = CompletableDeferred<Unit>()
        var authorized = true
        try {
            ChatListApiFixture().use { api ->
                SettingsApiFixture(api)
                val entered = CompletableDeferred<Unit>()
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun updateFeatureSwitches(
                            switches: Map<String, Boolean>,
                        ): FeatureSwitches {
                            val response = api.service.updateFeatureSwitches(switches)
                            entered.complete(Unit)
                            release.await()
                            return response
                        }
                    }
                val effective = mutableListOf<Map<String, Boolean>>()
                val model =
                    FeatureSwitchSettings(
                        backgroundScope,
                        service,
                        { authorized },
                        {},
                        {},
                        effective::add,
                        clock = TestTimeSource(),
                    )
                model.show()
                model.state.first { it.catalog.value != null }
                model.toggle("futureFeature", true)
                entered.await()
                authorized = false
                release.complete(Unit)
                runCurrent()
                assertFalse(
                    model.state.value.catalog.value!!
                        .items
                        .first { it.key == "futureFeature" }
                        .enabled,
                )
                assertFalse(effective.last().getValue("futureFeature"))
                assertTrue("futureFeature" in api.service.featureSwitches().enabled)
            }
        } finally {
            release.complete(Unit)
        }
    }
}
