@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.settings.ProactiveSetting as Setting
import ai.okou.android.settings.SettingsNotice as Notice
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class BlockingGate(startedCount: Int = 1) {
    val started = CountDownLatch(startedCount)
    val release = CountDownLatch(1)

    fun block() {
        started.countDown()
        check(release.await(10, TimeUnit.SECONDS))
    }

    suspend fun awaitStarted() =
        withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
}

internal fun withProactive(
    configure: ProactiveSettingsApiFixture.() -> Unit = {},
    block: suspend TestScope.(ChatListApiFixture, ProactiveSettingsApiFixture) -> Unit,
) = runTest {
    ChatListApiFixture().use { api ->
        block(api, ProactiveSettingsApiFixture(api).apply(configure))
    }
}

internal suspend fun withGate(
    startedCount: Int = 1,
    attach: (BlockingGate) -> Unit,
    block: suspend (BlockingGate) -> Unit,
) {
    val gate = BlockingGate(startedCount)
    attach(gate)
    try {
        block(gate)
    } finally {
        gate.release.countDown()
    }
}

class ProactiveSettingsModelTest {
    private val ProactiveSettingsModel.morning
        get() = morningBrief

    private val ProactiveSettingOwner.ui
        get() = state.value

    private fun withNoticeModel(
        configure: ProactiveSettingsApiFixture.() -> Unit = {},
        block:
            suspend TestScope.(
                ProactiveSettingsApiFixture,
                ProactiveSettingsModel,
                MutableStateFlow<List<Notice>>,
            ) -> Unit,
    ) =
        withProactive(configure) { api, fixture ->
            val notices = MutableStateFlow<List<Notice>>(emptyList())
            block(fixture, model(api) { notices.value += it }, notices)
        }

    private suspend fun withBlockedMorningToggle(
        fixture: ProactiveSettingsApiFixture,
        m: ProactiveSettingsModel,
        checkFalse: Boolean = false,
        block: suspend (BlockingGate) -> Unit,
    ) =
        withGate(attach = { g -> fixture.beforeMorningWrite = g::block }) { gate ->
            m.show()
            val _ =
                m.morning.await {
                    if (checkFalse) it.confirmed?.matches(false) == true else it.confirmed != null
                }
            m.morning.choose(true)
            gate.awaitStarted()
            block(gate)
        }

    private suspend fun ProactiveSettingOwner.await(p: (ProactiveSettingState) -> Boolean) =
        state.first(p)

    private suspend fun ProactiveSettingOwner.waitSettled(enabled: Boolean) {
        val _ = await { it.confirmed?.matches(enabled) == true && it.choice == null }
    }

    private suspend fun ProactiveSettingsModel.showMorning() {
        show()
        val _ = morning.await { it.confirmed != null }
    }

    private fun ProactiveSettingsApiFixture.readCount(name: String) = reads.count { it == name }

    private fun TestScope.nextNotice(notices: MutableStateFlow<List<Notice>>) =
        async(start = CoroutineStart.UNDISPATCHED) { notices.first { it.isNotEmpty() }.single() }

    @Test
    fun morningLoadsIndependentlyAndSuggestionsWritesBothChannelsFromPartial() =
        withProactive({ suggestionsEligible = false }) { api, fixture ->
            val m = model(api)
            runCurrent()
            assertTrue(fixture.reads.isEmpty())
            m.show()
            assertEquals(false, m.morning.await { it.confirmed != null }.enabled)
            val unavailable = m.suggestions.await { it.hidden }
            assertNull(unavailable.confirmed)
            assertFalse(unavailable.readFailed)
            assertEquals(1, fixture.readCount("suggestions"))
            assertTrue(fixture.reads.containsAll(listOf("morning-brief", "suggestions")))
            fixture.suggestionsEligible = true
            fixture.cardsEnabled = true
            m.leaveSettings()
            m.show()
            val partial = m.suggestions.await { it.confirmed?.partial == true }
            assertEquals(false, partial.confirmed?.enabled)
            assertEquals(true, partial.confirmed?.cardsEnabled)
            m.suggestions.choose(false)
            m.suggestions.waitSettled(false)
            assertEquals(listOf(Setting.Suggestions to false), fixture.writes)
            assertFalse(fixture.cardsEnabled)
        }

    @Test
    fun pendingMorningReadHasItsOwnClockAndLeavingClearsIt() = withProactive { api, fixture ->
        val m = model(api)
        withGate(attach = { g -> fixture.beforeMorningRead = g::block }) {
            assertNull(m.morning.ui.initialReadStartedAt)
            m.show()
            assertNull(m.suggestions.await { it.confirmed != null }.initialReadStartedAt)
            assertNull(m.morning.await { it.initialReadStartedAt != null }.confirmed)
            m.leaveSettings()
            assertNull(m.morning.ui.initialReadStartedAt)
        }
    }

    @Test
    fun rapidChangesKeepTheLatestIntentWhileTheOtherServiceCanSave() =
        withProactive { api, fixture ->
            val m = model(api)
            withGate(attach = { g -> fixture.beforeMorningWrite = g::block }) { gate ->
                m.showMorning()
                val _ = m.suggestions.await { it.confirmed != null }
                m.morning.choose(true)
                assertEquals(true, m.morning.ui.enabled)
                gate.awaitStarted()
                m.morning.choose(false)
                assertEquals(false, m.morning.ui.enabled)
                m.suggestions.choose(true)
                m.suggestions.waitSettled(true)
                assertEquals(
                    listOf(Setting.MorningBrief to true, Setting.Suggestions to true),
                    fixture.writes,
                )
                gate.release.countDown()
                m.morning.waitSettled(false)
                assertEquals(
                    listOf(true, false),
                    fixture.writes.filter { it.first == Setting.MorningBrief }.map { it.second },
                )
            }
        }

    @Test
    fun schedulingErrorPreservesTheSavedChoiceAndRejectionRestoresIt() =
        withNoticeModel({ scheduleError = true }) { fixture, m, notices ->
            m.showMorning()
            m.morning.choose(true)
            assertEquals(
                true,
                m.morning
                    .await { it.confirmed?.status == ProactiveStatus.Error && it.choice == null }
                    .enabled,
            )
            fixture.morningWriteStatus = 400
            val feedback = nextNotice(notices)
            m.morning.choose(false)
            assertEquals(false, m.morning.ui.enabled)
            assertEquals(Notice.MorningBriefSaveFailed, feedback.await())
            assertEquals(true, m.morning.ui.enabled)
            assertEquals(listOf(true, false), fixture.writes.map { it.second })
        }

    @Test
    fun revertingAQueuedMorningToggleDoesNotWriteAfterTheTimezoneGuardRejectsIt() =
        withNoticeModel({ morningWriteStatus = 409 }) { fixture, m, notices ->
            withBlockedMorningToggle(fixture, m, checkFalse = true) { gate ->
                m.morning.choose(false)
                assertEquals(false, m.morning.ui.enabled)
                val revertedAt = currentTime
                gate.release.countDown()
                val settled = m.morning.await { it.choice == null }
                assertEquals(revertedAt, currentTime)
                assertEquals(false, settled.enabled)
                assertEquals(listOf(Setting.MorningBrief to true), fixture.writes)
                runCurrent()
                assertTrue(notices.value.isEmpty())
            }
        }

    @Test
    fun ambiguousWriteRollsBackAndNormalRefreshAppliesTheServerValue() =
        withNoticeModel { fixture, m, notices ->
            m.showMorning()
            fixture.morningWriteStatus = 503
            fixture.commitBeforeError = true
            val failure = nextNotice(notices)
            m.morning.choose(true)
            assertEquals(true, m.morning.ui.enabled)
            val rolledBack = m.morning.await { it.choice == null }
            assertTrue(rolledBack.canChoose)
            assertEquals(false, rolledBack.enabled)
            assertEquals(Notice.MorningBriefSaveFailed, failure.await())
            assertEquals(1, fixture.readCount("morning-brief"))
            m.refresh()
            val _ = m.morning.await { it.enabled == true }
            assertEquals(listOf(Setting.MorningBrief to true), fixture.writes)
            assertEquals(2, fixture.readCount("morning-brief"))
        }

    @Test
    fun ambiguousSuggestionsSaveRestoresBothConfirmedChannelsUntilRefresh() =
        withNoticeModel { fixture, m, notices ->
            m.show()
            val _ = m.suggestions.await { it.confirmed?.matches(false) == true }
            fixture.suggestionsWriteStatus = 503
            fixture.commitBeforeError = true
            m.suggestions.choose(true)
            assertEquals(Notice.SuggestionsSaveFailed, notices.first { it.isNotEmpty() }.single())
            assertTrue(m.suggestions.ui.confirmed?.matches(false) == true)
            assertNull(m.suggestions.ui.choice)
            assertEquals(1, fixture.readCount("suggestions"))
            assertEquals(1, fixture.readCount("feed-sources"))
            m.refresh()
            val _ = m.suggestions.await { it.confirmed?.matches(true) == true }
            assertEquals(listOf(Setting.Suggestions to true), fixture.writes)
            assertEquals(2, fixture.readCount("suggestions"))
            assertEquals(2, fixture.readCount("feed-sources"))
        }

    @Test
    fun aNewerToggleFollowsAnAmbiguousWriteWithoutReadingBack() =
        withNoticeModel({ morningWriteStatus = 503 }) { fixture, m, notices ->
            withGate(
                attach = { g ->
                    fixture.beforeMorningWrite = {
                        if (fixture.writes.size == 1) g.block()
                        else fixture.morningWriteStatus = 200
                    }
                },
            ) { gate ->
                m.showMorning()
                m.morning.choose(true)
                gate.awaitStarted()
                m.morning.choose(false)
                assertEquals(false, m.morning.ui.enabled)
                assertEquals(listOf(true), fixture.writes.map { it.second })
                gate.release.countDown()
                assertEquals(false, m.morning.await { it.choice == null }.confirmed?.enabled)
                assertTrue(notices.value.isEmpty())
                assertEquals(listOf(true, false), fixture.writes.map { it.second })
                assertEquals(1, fixture.readCount("morning-brief"))
            }
        }

    @Test
    fun aQueuedRefreshWaitsForTheChoiceAfterCancellingItsOlderRead() =
        withProactive { api, fixture ->
            val scope =
                CoroutineScope(
                    backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler),
                )
            val m = model(api, scope = scope)
            m.showMorning()
            val firstRefreshValue = CompletableDeferred<Boolean>()
            withGate(
                attach = { oldRead ->
                    fixture.beforeMorningRead = {
                        if (oldRead.started.count != 0L) oldRead.block()
                        else {
                            val _ = firstRefreshValue.complete(fixture.morningEnabled)
                        }
                    }
                },
            ) { oldRead ->
                withGate(attach = { write -> fixture.beforeMorningWrite = write::block }) { write ->
                    m.refresh()
                    oldRead.awaitStarted()
                    m.refresh()
                    m.morning.choose(true)
                    write.awaitStarted()
                    oldRead.release.countDown()
                    write.release.countDown()
                    m.morning.waitSettled(true)
                    assertTrue(firstRefreshValue.await())
                }
            }
        }

    @Test
    fun aRefreshDuringAnOldReadObservesTheNewTimezone() =
        withProactive({ morningNeedsTimezone = true }) { api, fixture ->
            val m = model(api)
            withGate(attach = { g -> fixture.beforeMorningRead = g::block }) { gate ->
                m.show()
                gate.awaitStarted()
                fixture.morningNeedsTimezone = false
                m.refresh()
                gate.release.countDown()
                val _ = m.morning.await { it.confirmed?.needsTimezone == false }
                assertEquals(2, fixture.readCount("morning-brief"))
            }
        }

    @Test
    fun retiredWorkspaceCannotPublishAReadReleasedAfterItsAuthorizationChanges() =
        withProactive { api, fixture ->
            val job = Job(backgroundScope.coroutineContext[Job])
            var authorized = true
            val m =
                model(
                    api,
                    scope = CoroutineScope(backgroundScope.coroutineContext + job),
                    authorized = { authorized },
                )
            try {
                withGate(attach = { g -> fixture.beforeMorningRead = g::block }) { gate ->
                    m.show()
                    gate.awaitStarted()
                    val inFlight = job.children.toList()
                    authorized = false
                    gate.release.countDown()
                    inFlight.forEach { it.join() }
                    assertNull(m.morning.ui.confirmed)
                }
            } finally {
                job.cancelAndJoin()
            }
        }

    @Test
    fun hidingSubpageRetainsFailureReportingUntilLeavingSettings() =
        withNoticeModel({ morningWriteStatus = 400 }) { fixture, m, notices ->
            withBlockedMorningToggle(fixture, m) { gate ->
                m.hidePage()
                gate.release.countDown()
                assertEquals(
                    Notice.MorningBriefSaveFailed,
                    notices.first { it.isNotEmpty() }.single(),
                )
                assertEquals(false, m.morning.ui.enabled)
            }
        }

    @Test
    fun leavingSettingsSuppressesLateRollbackNoticeFromExitedVisit() =
        withNoticeModel({ morningWriteStatus = 400 }) { fixture, m, notices ->
            withBlockedMorningToggle(fixture, m) { gate ->
                m.leaveSettings()
                m.show()
                gate.release.countDown()
                val _ = m.morning.await { it.choice == null }
                runCurrent()
                assertTrue(notices.value.isEmpty())
            }
        }

    @Test
    fun write403EvictsMemoryAndDiskCacheForAllFiveSettings() = withProactive { api, fixture ->
        val dir = java.nio.file.Files.createTempDirectory("proactive-write-403").toFile()
        try {
            val cache =
                WorkspaceSettingsCache.create(backgroundScope) {
                    dir.resolve("proactive.preferences_pb")
                }
            val notices = MutableStateFlow<List<Notice>>(emptyList())
            val m =
                ProactiveSettingsModel(
                    backgroundScope,
                    api.service.proactivePreferences,
                    api.identity,
                    cache,
                    authorized = { true },
                    onSessionFailure = {},
                    notice = { notices.value += it },
                    clock = TimeSource.Monotonic,
                )
            m.show()
            for (setting in Setting.entries) {
                val _ = m[setting].await { it.confirmed != null }
            }

            fixture.morningWriteStatus = 403
            fixture.suggestionsWriteStatus = 403
            fixture.sourceWriteStatus = 403
            for (setting in Setting.entries) {
                val current = checkNotNull(m[setting].ui.confirmed).enabled
                m[setting].choose(!current)
            }
            for (setting in Setting.entries) {
                val state = m[setting].await { it.confirmed == null && it.choice == null }
                if (setting == Setting.Suggestions) {
                    assertTrue(state.hidden)
                    assertFalse(state.readFailed)
                } else {
                    assertTrue(state.readFailed)
                }
                assertNull(
                    cache.load(
                        api.identity,
                        setting.cacheKey,
                        ProactivePreference.serializer(),
                    ),
                )
            }
            assertEquals(5, notices.value.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun TestScope.model(
        api: ChatListApiFixture,
        scope: CoroutineScope = backgroundScope,
        authorized: () -> Boolean = { true },
        notice: (Notice) -> Unit = {},
    ) =
        ProactiveSettingsModel(
            scope,
            api.service.proactivePreferences,
            api.identity,
            null,
            authorized,
            {},
            notice,
            clock = TimeSource.Monotonic,
        )
}
