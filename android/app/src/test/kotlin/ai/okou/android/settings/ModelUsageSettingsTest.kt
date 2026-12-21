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
import kotlinx.coroutines.test.TestScope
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
    private fun withRelease(block: suspend TestScope.(CompletableDeferred<Unit>) -> Unit) =
        runTest {
            val release = CompletableDeferred<Unit>()
            try {
                block(release)
            } finally {
                release.complete(Unit)
            }
        }

    private suspend fun TestScope.withModelUsage(
        isAuthorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        onSwitchDisabled: () -> Unit = {},
        intercept:
            (suspend (
                ModelUsageRange,
                String,
                suspend () -> ModelUsageSnapshot,
            ) -> ModelUsageSnapshot)? =
            null,
        block: suspend (SettingsApiFixture, ModelUsageSettings, TestTimeSource) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val clock = TestTimeSource()
            val service =
                if (intercept == null) api.service
                else
                    object : WorkspaceSession by api.service {
                        override suspend fun subscriptionTokenUsage(
                            range: ModelUsageRange,
                            timezone: String,
                        ): ModelUsageSnapshot =
                            intercept(range, timezone) {
                                api.service.subscriptionTokenUsage(range, timezone)
                            }
                    }
            val model =
                ModelUsageSettings(
                    backgroundScope,
                    service,
                    isAuthorized,
                    onSessionFailure,
                    onSwitchDisabled,
                    clock = clock,
                )
            block(fixture, model, clock)
        }
    }

    @Test
    fun freshReentryIsSilentAndExpiredReentryDiffersFromForegroundRefresh() =
        withRelease { release ->
            val enteredThirdRead = CompletableDeferred<Unit>()
            var reads = 0
            withModelUsage(
                onSessionFailure = {},
                intercept = { _, _, proceed ->
                    if (++reads == 3) {
                        enteredThirdRead.complete(Unit)
                        release.await()
                    }
                    proceed()
                },
            ) { fixture, model, clock ->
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
        }

    @Test
    fun rangeSwitchCancelsStaleInFlightReadAndUsesCachedSnapshot() = withRelease { releaseToday ->
        val enteredToday = CompletableDeferred<Unit>()
        withModelUsage(
            intercept = { range, _, proceed ->
                if (range == ModelUsageRange.Today) {
                    enteredToday.complete(Unit)
                    releaseToday.await()
                }
                proceed()
            },
        ) { fixture, model, _ ->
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
    }

    @Test
    fun timezoneChangeRequestsUpdatedTimezoneWithoutReusingOldTimezoneCache() = runTest {
        withModelUsage { fixture, model, _ ->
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
    fun switchDisabledBeforeHideDiscardsLateSuccessAndReopensUncached() = withRelease { release ->
        val refreshReady = CompletableDeferred<Unit>()
        var reads = 0
        withModelUsage(
            onSessionFailure = {},
            intercept = { _, _, proceed ->
                val response = proceed()
                if (++reads == 2) {
                    refreshReady.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
                response
            },
        ) { fixture, model, _ ->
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
    }

    @Test
    fun http404ClearsCacheAndNotifiesSwitchDisabled() = runTest {
        var disabledCount = 0
        withModelUsage(onSwitchDisabled = { disabledCount++ }) { fixture, model, _ ->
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
            withModelUsage(onSessionFailure = {}) { fixture, model, _ ->
                fixture.modelUsageStatus = 400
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
        withModelUsage { _, model, _ ->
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
    fun retiredOwnerCannotPublishLateUsageAndSessionFailureClearsSnapshots() =
        withRelease { release ->
            var authorized = true
            val entered = CompletableDeferred<Unit>()
            withModelUsage(
                isAuthorized = { authorized },
                onSessionFailure = {},
                intercept = { _, _, proceed ->
                    val response = proceed()
                    entered.complete(Unit)
                    release.await()
                    response
                },
            ) { _, model, _ ->
                model.show("UTC")
                entered.await()
                authorized = false
                model.synchronizeAfterSessionFailure()
                release.complete(Unit)
                runCurrent()
                assertNull(model.state.value.data.value)
            }
        }

    @Test
    fun http403EvictsAllCachedRangeSnapshotsWithoutRefreshFailure() = runTest {
        withModelUsage(onSessionFailure = {}) { fixture, model, _ ->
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
