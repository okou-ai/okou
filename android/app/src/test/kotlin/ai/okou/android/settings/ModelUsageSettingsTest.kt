package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.auth.WorkspaceSession
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModelUsageSettingsTest {
    @Test
    fun freshReentryIsSilentAndExpiredReentryDiffersFromForegroundRefresh() = runTest {
        val release = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                val clock = TestTimeSource()
                val enteredThirdRead = CompletableDeferred<Unit>()
                var reads = 0
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun subscriptionTokenUsage(
                            range: ModelUsageRange,
                            timezone: String,
                        ): ModelUsageSnapshot {
                            if (++reads == 3) {
                                enteredThirdRead.complete(Unit)
                                release.await()
                            }
                            return api.service.subscriptionTokenUsage(range, timezone)
                        }
                    }
                val model =
                    ModelUsageSettings(backgroundScope, service, { true }, {}, {}, clock = clock)
                runCurrent()
                assertEquals(0, fixture.modelUsageReads.size)

                model.show("Asia/Shanghai")
                model.state.first { it.data.value != null }
                assertEquals(listOf("today" to "Asia/Shanghai"), fixture.modelUsageReads.toList())

                model.hide()
                fixture.modelUsageStatus = 400
                model.show("Asia/Shanghai")
                runCurrent()
                assertNotNull(model.state.value.data.value)
                assertFalse(model.state.value.data.refreshing)
                model.state.first { it.data.unavailable }
                assertNotNull(model.state.value.data.refreshFailure)

                clock += 11.minutes
                model.setForeground(false)
                model.setForeground(true)
                enteredThirdRead.await()
                assertTrue(model.state.value.data.refreshing)
                assertNotNull(model.state.value.data.value)
                release.complete(Unit)
                model.state.first { it.data.unavailable && !it.data.refreshing }
                assertNotNull(model.state.value.data.value)

                model.hide()
                model.show("Asia/Shanghai")
                assertNull(model.state.value.data.value)
                model.state.first { it.data.initialFailure }
                model.hide()
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun rangeSwitchCancelsStaleInFlightReadAndUsesCachedSnapshot() = runTest {
        val releaseToday = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                val enteredToday = CompletableDeferred<Unit>()
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun subscriptionTokenUsage(
                            range: ModelUsageRange,
                            timezone: String,
                        ): ModelUsageSnapshot {
                            if (range == ModelUsageRange.Today) {
                                enteredToday.complete(Unit)
                                releaseToday.await()
                            }
                            return api.service.subscriptionTokenUsage(range, timezone)
                        }
                    }
                val model =
                    ModelUsageSettings(
                        backgroundScope,
                        service,
                        { true },
                        { throw it },
                        {},
                        clock = TestTimeSource(),
                    )
                model.show("America/Los_Angeles")
                enteredToday.await()

                model.selectRange(ModelUsageRange.Last7Days)
                val sevenDay = model.state.first { it.data.value != null }
                assertEquals(ModelUsageRange.Last7Days, sevenDay.selectedRange)
                assertEquals("Dec 11", sevenDay.data.value!!.buckets.first().label)

                releaseToday.complete(Unit)
                runCurrent()
                assertEquals(ModelUsageRange.Last7Days, model.state.value.selectedRange)
                assertEquals("Dec 11", model.state.value.data.value!!.buckets.first().label)
                assertEquals(
                    listOf("7d" to "America/Los_Angeles"),
                    fixture.modelUsageReads.toList(),
                )
            }
        } finally {
            releaseToday.complete(Unit)
        }
    }

    @Test
    fun timezoneChangeRequestsUpdatedTimezoneWithoutReusingOldTimezoneCache() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val model =
                ModelUsageSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    { throw it },
                    {},
                    clock = TestTimeSource(),
                )
            model.show("Asia/Shanghai")
            val shanghai = model.state.first { it.data.value?.timezone == "Asia/Shanghai" }
            assertEquals("Asia/Shanghai", shanghai.timezone)

            model.setTimezone("America/New_York")
            val ny = model.state.first { it.data.value?.timezone == "America/New_York" }
            assertEquals("America/New_York", ny.timezone)
            assertEquals(
                listOf("today" to "Asia/Shanghai", "today" to "America/New_York"),
                fixture.modelUsageReads.toList(),
            )
        }
    }

    @Test
    fun switchDisabledBeforeHideDiscardsLateSuccessAndReopensUncached() = runTest {
        val release = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                val refreshReady = CompletableDeferred<Unit>()
                var reads = 0
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun subscriptionTokenUsage(
                            range: ModelUsageRange,
                            timezone: String,
                        ): ModelUsageSnapshot {
                            val response = api.service.subscriptionTokenUsage(range, timezone)
                            if (++reads == 2) {
                                refreshReady.complete(Unit)
                                withContext(NonCancellable) { release.await() }
                            }
                            return response
                        }
                    }
                val model =
                    ModelUsageSettings(backgroundScope, service, { true }, {}, {}, TestTimeSource())
                model.show("UTC")
                val cached = model.state.first { it.data.value != null }.data.value
                model.hide()
                model.show("UTC")
                assertEquals(cached, model.state.value.data.value)
                refreshReady.await()

                model.clearUsage()
                assertNull(model.state.value.data.value)
                release.complete(Unit)
                runCurrent()
                assertNull(model.state.value.data.value)
                model.hide()

                fixture.modelUsageStatus = 400
                model.show("UTC")
                assertNull(model.state.value.data.value)
                val failed = model.state.first { it.data.unavailable }
                assertTrue(failed.data.initialFailure)
                assertNull(failed.data.refreshFailure)
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun http404ClearsCacheAndNotifiesSwitchDisabled() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            var disabledCount = 0
            val model =
                ModelUsageSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    { throw it },
                    onSwitchDisabled = { disabledCount++ },
                    clock = TestTimeSource(),
                )
            model.show("UTC")
            model.state.first { it.data.value != null }

            fixture.modelUsageStatus = 404
            model.selectRange(ModelUsageRange.Yesterday)
            model.state.first { disabledCount == 1 }
            assertEquals(1, disabledCount)
            assertNull(model.state.value.data.value)
            assertEquals(ModelUsageRange.Today, model.state.value.selectedRange)
        }
    }

    @Test
    fun initialFailureIsUnavailableWhileCachedRefreshFailureRetainsSnapshotAndDismisses() =
        runTest {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.modelUsageStatus = 400
                val model =
                    ModelUsageSettings(
                        backgroundScope,
                        api.service,
                        { true },
                        {},
                        {},
                        clock = TestTimeSource(),
                    )
                model.show("UTC")
                val failed = model.state.first { it.data.initialFailure }
                assertNull(failed.data.value)
                assertNull(failed.data.refreshFailure)

                fixture.modelUsageStatus = 200
                model.hide()
                model.show("UTC")
                model.state.first { it.data.value != null }

                fixture.modelUsageStatus = 400
                model.setForeground(false)
                model.setForeground(true)
                val cachedFailure = model.state.first { it.data.refreshFailure != null }
                assertNotNull(cachedFailure.data.value)
                val receipt = checkNotNull(cachedFailure.data.refreshFailure)
                model.dismissRefreshFailure(receipt)
                assertNull(model.state.value.data.refreshFailure)
                assertNotNull(model.state.value.data.value)
            }
        }

    @Test
    fun leaveSettingsResetsSelectedRangeWhilePreservingFreshCache() = runTest {
        ChatListApiFixture().use { api ->
            SettingsApiFixture(api)
            val model =
                ModelUsageSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    { throw it },
                    {},
                    clock = TestTimeSource(),
                )
            model.show("Asia/Tokyo")
            model.state.first { it.data.value != null }
            model.selectRange(ModelUsageRange.Last7Days)
            model.state.first {
                it.selectedRange == ModelUsageRange.Last7Days && it.data.value != null
            }

            model.leaveSettings()
            assertEquals(ModelUsageRange.Today, model.state.value.selectedRange)
            assertNull(model.state.value.data.value)

            model.show("Asia/Tokyo", foreground = false)
            assertEquals(ModelUsageRange.Today, model.state.value.selectedRange)
            assertNotNull(model.state.value.data.value)
        }
    }

    @Test
    fun retiredOwnerCannotPublishLateUsageAndSessionFailureClearsSnapshots() = runTest {
        val release = CompletableDeferred<Unit>()
        var authorized = true
        try {
            ChatListApiFixture().use { api ->
                SettingsApiFixture(api)
                val entered = CompletableDeferred<Unit>()
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun subscriptionTokenUsage(
                            range: ModelUsageRange,
                            timezone: String,
                        ): ModelUsageSnapshot {
                            val response = api.service.subscriptionTokenUsage(range, timezone)
                            entered.complete(Unit)
                            release.await()
                            return response
                        }
                    }
                val model =
                    ModelUsageSettings(
                        backgroundScope,
                        service,
                        { authorized },
                        {},
                        {},
                        clock = TestTimeSource(),
                    )
                model.show("UTC")
                entered.await()
                authorized = false
                model.synchronizeAfterSessionFailure()
                release.complete(Unit)
                runCurrent()
                assertNull(model.state.value.data.value)
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun http403EvictsAllCachedRangeSnapshotsWithoutRefreshFailure() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val model =
                ModelUsageSettings(
                    backgroundScope,
                    api.service,
                    { true },
                    {},
                    {},
                    clock = TestTimeSource(),
                )
            model.show("UTC")
            model.state.first { it.data.value != null }
            model.selectRange(ModelUsageRange.Last7Days)
            model.state.first {
                it.selectedRange == ModelUsageRange.Last7Days && it.data.value != null
            }

            fixture.modelUsageStatus = 403
            model.setForeground(false)
            model.setForeground(true)
            val denied = model.state.first { it.data.unavailable && !it.data.refreshing }
            assertEquals(ModelUsageRange.Last7Days, denied.selectedRange)
            assertNull(denied.data.value)
            assertTrue(denied.data.initialFailure)
            assertNull(denied.data.refreshFailure)

            fixture.modelUsageStatus = 400
            model.selectRange(ModelUsageRange.Today)
            assertNull(model.state.value.data.value)
            val todayFailed = model.state.first { it.data.unavailable && !it.data.refreshing }
            assertNull(todayFailed.data.value)
            assertTrue(todayFailed.data.initialFailure)
            assertNull(todayFailed.data.refreshFailure)
        }
    }
}
