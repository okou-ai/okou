@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.httpError
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.runChatApiTest
import ai.okou.android.settings.ProactiveSetting as Setting
import ai.okou.android.settings.SettingsNotice as Notice
import androidx.datastore.core.FileStorage
import androidx.datastore.core.Serializer
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.*
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

private class BlockingGate(startedCount: Int = 1) {
    val started = CountDownLatch(startedCount)
    val release = CountDownLatch(1)

    fun block() {
        started.countDown()
        check(release.await(10, TimeUnit.SECONDS))
    }

    suspend fun awaitStarted() =
        withContext(Dispatchers.IO) { assertTrue(started.await(10, TimeUnit.SECONDS)) }
}

private fun withProactive(
    configure: ProactiveSettingsApiFixture.() -> Unit = {},
    block: suspend TestScope.(ChatListApiFixture, ProactiveSettingsApiFixture) -> Unit,
) = runChatApiTest { api -> block(api, ProactiveSettingsApiFixture(api).apply(configure)) }

private suspend fun withGate(
    startedCount: Int = 1,
    attach: (BlockingGate) -> Unit,
    block: suspend (BlockingGate) -> Unit,
) {
    val gate = BlockingGate(startedCount)
    attach(gate)
    releaseLatches(gate.release) { block(gate) }
}

private fun TestScope.proactiveModel(
    api: ChatListApiFixture,
    cache: WorkspaceSettingsCache? = null,
    identity: WorkspaceIdentity = api.identity,
    scope: CoroutineScope = backgroundScope,
    authorized: () -> Boolean = { true },
    onSessionFailure: (Exception) -> Unit = {},
    nowMillis: () -> Long = System::currentTimeMillis,
    notice: (Notice) -> Unit = {},
) =
    ProactiveSettingsModel(
        scope,
        api.service.proactivePreferences,
        identity,
        cache,
        authorized,
        onSessionFailure,
        notice,
        nowMillis = nowMillis,
        clock = TimeSource.Monotonic,
    )

private suspend fun ProactiveSettingOwner.awaitConfirmed(enabled: Boolean) = state.first {
    it.choice == null && it.confirmed?.matches(enabled) == true
}

private suspend fun TestScope.withControlledToken(
    token: suspend () -> String,
    identity: WorkspaceIdentity =
        WorkspaceIdentity("https://example.test", "member", "session", "workspace"),
    cache: WorkspaceSettingsCache? = null,
    onSessionFailure: (Exception) -> Unit = { throw it },
    block: suspend (ProactiveSettingsModel) -> Unit,
) {
    ApiTransport(
            identity.apiOrigin.toHttpUrl(),
            tokens = { token() },
            version = "0.1.0",
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        .use { transport ->
            coroutineScope {
                val model =
                    ProactiveSettingsModel(
                        this,
                        ProactivePreferencesService(transport),
                        identity,
                        cache,
                        authorized = { true },
                        onSessionFailure = onSessionFailure,
                        notice = {},
                        clock = TimeSource.Monotonic,
                    )
                block(model)
            }
        }
}

class ProactiveSettingsModelTest {
    @get:Rule val temporary = TemporaryFolder()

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
            block(fixture, proactiveModel(api) { notices.value += it }, notices)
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

    private suspend fun ProactiveSettingsModel.showMorning() {
        show()
        val _ = morning.await { it.confirmed != null }
    }

    private fun ProactiveSettingsApiFixture.readCount(name: String) = reads.count { it == name }

    private fun TestScope.nextNotice(notices: MutableStateFlow<List<Notice>>) =
        async(start = CoroutineStart.UNDISPATCHED) { notices.first { it.isNotEmpty() }.single() }

    @Test
    fun preferenceRetryConsumesEarlierRefreshButKeepsOneAfterDispatch() =
        withProactive { api, fixture ->
            for (late in listOf(false, true)) {
                val start = testScheduler.currentTime
                val attempts = mutableListOf<Long>()
                val held = CompletableDeferred<Unit>()
                withControlledToken(
                    token = {
                        attempts += testScheduler.currentTime - start
                        if (attempts.size == 1) throw httpError(503)
                        if (attempts.size == 2) held.await()
                        fixture.morningEnabled = attempts.size == 3
                        "fixture-token"
                    },
                    identity = api.identity,
                ) { model ->
                    val owner = model.morning
                    runStep { owner.show() }
                    advanceAndRun(1_000)
                    model.refresh()
                    advanceAndRun(2_500)
                    if (late) repeat(2) { model.refresh() }
                    held.complete(Unit)
                    val settled = owner.awaitConfirmed(late)
                    val expected = if (late) listOf(0L, 3_000L, 3_500L) else listOf(0L, 3_000L)
                    assertEquals(expected, attempts)
                    assertNull(settled.initialReadStartedAt)
                }
            }
        }

    @Test
    fun pendingPreferenceRefreshCannotRestartRateLimitBudget() = runTest {
        val attempts = mutableListOf<Long>()
        withControlledToken({
            attempts += testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }) { model ->
            val owner = model.morning
            runStep { owner.show() }
            val started = checkNotNull(owner.ui.initialReadStartedAt)
            advanceAndRun(1_000)
            model.refresh()
            advanceAndRun(8_000)
            assertEquals(started, owner.ui.initialReadStartedAt)
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
            assertTrue(owner.ui.readFailed)
            assertNull(owner.ui.initialReadStartedAt)
        }
    }

    @Test
    fun preferenceDenialClearsConfirmationAndDropsPendingRefresh() {
        for (status in listOf(401, 403, 404, 426)) {
            withProactive { api, fixture ->
                val reported = mutableListOf<Exception>()
                val model = proactiveModel(api, onSessionFailure = { reported += it })
                val owner = model.suggestions
                owner.show()
                owner.awaitConfirmed(false)
                fixture.sourcesReadStatus = status
                val feed = BlockingGate()
                val schedule = BlockingGate()
                fixture.beforeSourcesReadResponse = feed::block
                fixture.beforeSuggestionsReadResponse = schedule::block
                releaseLatches(feed.release, schedule.release) {
                    model.refresh()
                    feed.awaitStarted()
                    schedule.awaitStarted()
                    model.refresh()
                    val denied = feed.release.signalAndAwait { owner.state.first { it.hidden } }
                    assertNull(denied.confirmed)
                    assertEquals(2, fixture.readCount("feed-sources"))
                    if (status == 401 || status == 426)
                        assertTrue(reported.single().isWorkspaceSessionFailure())
                    else assertTrue(reported.isEmpty())
                }
            }
        }
    }

    @Test
    fun morningLoadsIndependentlyAndSuggestionsWritesBothChannelsFromPartial() =
        withProactive({ suggestionsEligible = false }) { api, fixture ->
            val m = proactiveModel(api)
            expectCurrent { assertTrue(fixture.reads.isEmpty()) }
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
            m.suggestions.awaitConfirmed(false)
            assertEquals(listOf(Setting.Suggestions to false), fixture.writes)
            assertFalse(fixture.cardsEnabled)
        }

    @Test
    fun pendingMorningReadHasItsOwnClockAndLeavingClearsIt() = withProactive { api, fixture ->
        val m = proactiveModel(api)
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
    fun schedulingErrorPreservesTheSavedChoiceAndRejectionRestoresIt() =
        withNoticeModel({ scheduleError = true }) { fixture, m, notices ->
            m.showMorning()
            m.morning.choose(true)
            val actual =
                m.morning
                    .await { it.confirmed?.status == ProactiveStatus.Error && it.choice == null }
                    .enabled
            assertEquals(true, actual)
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
                expectCurrent { assertTrue(notices.value.isEmpty()) }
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
            val m = proactiveModel(api, scope = scope)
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
                    write.release.signalAndAwait { m.morning.awaitConfirmed(true) }
                    assertTrue(firstRefreshValue.await())
                }
            }
        }

    @Test
    fun aRefreshDuringAnOldReadObservesTheNewTimezone() =
        withProactive({ morningNeedsTimezone = true }) { api, fixture ->
            val m = proactiveModel(api)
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
            val scope = CoroutineScope(backgroundScope.coroutineContext + job)
            val m = proactiveModel(api, scope = scope, authorized = { authorized })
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
                val actual = notices.first { it.isNotEmpty() }.single()
                assertEquals(Notice.MorningBriefSaveFailed, actual)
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
                expectCurrent { assertTrue(notices.value.isEmpty()) }
            }
        }

    @Test
    fun write403EvictsMemoryAndDiskCacheForAllFiveSettings() = withProactive { api, fixture ->
        val dir = temporary.newFolder()
        try {
            val cache =
                WorkspaceSettingsCache.create(backgroundScope) {
                    dir.resolve("proactive.preferences_pb")
                }
            val notices = MutableStateFlow<List<Notice>>(emptyList())
            val m = proactiveModel(api, cache = cache) { notices.value += it }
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
                    cache.load(api.identity, setting.cacheKey, ProactivePreference.serializer()),
                )
            }
            assertEquals(5, notices.value.size)
            val expected =
                setOf(
                    Notice.MorningBriefSaveFailed,
                    Notice.SuggestionsSaveFailed,
                    Notice.WhatsNewSaveFailed,
                    Notice.OffersSaveFailed,
                    Notice.SystemUpdatesSaveFailed,
                )
            assertEquals(expected, notices.value.toSet())
        } finally {
            cancelAndJoinFixtureJobs(listOf(backgroundScope.coroutineContext.job))
        }
    }
}

class ProactiveSettingsPersistenceTest {
    @get:Rule val temporary = TemporaryFolder()

    private var writes = 0
    private var failNextWrite = false
    private val serializer =
        object : Serializer<Preferences> by PreferencesFileSerializer {
            override suspend fun writeTo(t: Preferences, output: OutputStream) {
                if (failNextWrite) {
                    failNextWrite = false
                    throw IOException("Cache unavailable")
                }
                PreferencesFileSerializer.writeTo(t, output)
                writes++
            }
        }

    private fun TestScope.countingCache(): WorkspaceSettingsCache {
        val file = temporary.newFolder().resolve("proactive.preferences_pb")
        val store =
            PreferenceDataStoreFactory.create(
                storage = FileStorage(serializer) { file },
                scope = backgroundScope,
            )
        return WorkspaceSettingsCache(store, backgroundScope)
    }

    private suspend fun WorkspaceSettingsCache.saved(api: ChatListApiFixture, setting: Setting) =
        load(api.identity, setting.cacheKey, ProactivePreference.serializer())?.value

    @Test
    fun foregroundReadsAllSettingsWithoutRewritingUnchangedValues() =
        withProactive { api, fixture ->
            val cache = countingCache()
            var now = 1_000L
            val initialWrites = coroutineScope {
                val model = proactiveModel(api, cache, scope = this, nowMillis = { now })
                model.show()
                for (setting in Setting.entries) {
                    val confirmed = model[setting].state.first { it.confirmed != null }.confirmed
                    assertEquals(confirmed, cache.saved(api, setting))
                }
                model.hidePage()
                val before = writes
                now += 100_000
                model.show()
                before
            }

            // The model scope has finished all reads. An ordered load drains the cache writes.
            assertEquals(true, cache.saved(api, Setting.Offers)?.enabled)
            assertEquals(initialWrites, writes)
            assertEquals(
                mapOf("morning-brief" to 2, "suggestions" to 2, "feed-sources" to 2),
                fixture.reads.groupingBy { it }.eachCount(),
            )
        }

    @Test
    fun changedSourcesPersistTogetherBeforeTheSuggestionsScheduleArrives() =
        withProactive { api, fixture ->
            val cache = countingCache()
            val model = proactiveModel(api, cache)
            val sources = listOf(Setting.WhatsNew, Setting.Offers, Setting.SystemUpdates)
            model.show()
            for (source in sources) model[source].awaitConfirmed(true)
            model.morningBrief.awaitConfirmed(false)
            model.suggestions.awaitConfirmed(false)
            val original = cache.saved(api, Setting.Suggestions)
            val before = writes

            fixture.whatsNew = false
            fixture.offers = false
            fixture.systemUpdates = false
            fixture.cardsEnabled = true
            withGate(attach = { fixture.beforeSuggestionsReadResponse = it::block }) { schedule ->
                model.refresh()
                schedule.awaitStarted()
                for (source in sources) {
                    model[source].awaitConfirmed(false)
                    assertEquals(false, cache.saved(api, source)?.enabled)
                }
                assertEquals(original, cache.saved(api, Setting.Suggestions))
                assertEquals(before + 1, writes)
            }
            val updated = model.suggestions.state.first { it.confirmed?.cardsEnabled == true }
            assertEquals(updated.confirmed, cache.saved(api, Setting.Suggestions))
            assertEquals(before + 2, writes)
        }

    @Test
    fun identicalReadRepairsAFailedCacheSaveAfterASuccessfulToggle() = withProactive { api, _ ->
        val cache = countingCache()
        coroutineScope {
            val offers = proactiveModel(api, cache, scope = this)[Setting.Offers]
            offers.show()
            offers.awaitConfirmed(true)
            assertEquals(true, cache.saved(api, Setting.Offers)?.enabled)
            failNextWrite = true
            offers.choose(false)
            offers.awaitConfirmed(false)
            assertEquals(true, cache.saved(api, Setting.Offers)?.enabled)
            assertEquals(1, writes)
            offers.refresh()
        }
        assertEquals(false, cache.saved(api, Setting.Offers)?.enabled)
        assertEquals(2, writes)
    }
}

class ForYouSourceSettingsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun openingSharesTheSourceReadAndAppliesTheServerDefaults() = withProactive { api, fixture ->
        val model = proactiveModel(api)
        assertTrue(fixture.reads.isEmpty())
        model.show()

        for (source in sources) model[source].awaitConfirmed(true)
        model.suggestions.awaitConfirmed(false)
        model.morningBrief.awaitConfirmed(false)
        assertEquals(1, fixture.reads.count { it == "feed-sources" })
    }

    @Test
    fun refreshDuringSharedBackoffKeepsLaterRowsOnTheSameRetrySchedule() = runTest {
        val attempts = mutableListOf<Long>()
        withControlledToken({
            attempts += testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }) { model ->
            val first = model[Setting.WhatsNew]
            val late = model[Setting.Offers]
            runStep { first.show() }
            advanceAndRun(100)
            model.refresh()
            // Another row reaches the feed after restoring its cache.
            advanceAndRun(100)
            late.show()
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
            assertTrue(first.state.value.readFailed)
            assertTrue(late.state.value.readFailed)
        }
    }

    @Test
    fun refreshDuringTheSharedRetryDoesNotStartAParallelRequestForALaterRow() = runTest {
        val attempts = mutableListOf<Long>()
        val retry = CompletableDeferred<Unit>()
        withControlledToken({
            attempts += testScheduler.currentTime
            if (attempts.size == 2) retry.await()
            throw httpError(429, retryAfter = 9)
        }) { model ->
            val first = model[Setting.WhatsNew]
            val late = model[Setting.Offers]
            runStep { first.show() }
            advanceAndRun(200)
            runStep { late.show() }
            advanceAndRun(8_900)
            model.refresh()
            // Cross the point where an independent retry for the late row would be due.
            advanceAndRun(300)
            settleAfter { retry.complete(Unit) }
            assertEquals(listOf(0L, 9_000L, 18_400L), attempts)
            assertTrue(first.state.value.readFailed)
            assertTrue(late.state.value.readFailed)
        }
    }

    @Test
    fun denialOfTheSharedRequestStopsRowsJoiningAfterRefresh() = runTest {
        var attempts = 0
        val held = CompletableDeferred<Unit>()
        withControlledToken({
            attempts++
            held.await()
            throw httpError(403)
        }) { model ->
            val first = model[Setting.WhatsNew]
            val late = model[Setting.Offers]
            runStep { first.show() }
            model.refresh()
            runStep { late.show() }
            settleAfter { held.complete(Unit) }
            val afterDenial = model[Setting.SystemUpdates]
            runStep { afterDenial.show() }
            assertTrue(afterDenial.state.value.readFailed)
            assertEquals(1, attempts)
            assertTrue(first.state.value.readFailed)
            assertTrue(late.state.value.readFailed)
        }
    }

    @Test
    fun feedDenialStopsTheSuggestionsScheduleDuringBackoff() = runTest {
        val held = CompletableDeferred<Unit>()
        var attempts = 0
        withControlledToken({
            if (++attempts == 1) {
                held.await()
                throw httpError(403)
            }
            throw httpError(429, retryAfter = 9)
        }) { model ->
            // Hold the shared feed first so the next request is the Suggestions schedule.
            runStep { model[Setting.Offers].show() }
            runStep { model.suggestions.show() }
            advanceAndRun(1_000)
            model.refresh()
            runStep { held.complete(Unit) }
            assertTrue(model.suggestions.state.value.hidden)
            advanceUntilIdle()
            assertEquals(2, attempts)
        }
    }

    @Test
    fun feedDenialClearsCachedSuggestionsEvenAfterScheduleRetriesEnd() =
        withProactive { api, fixture ->
            val model = proactiveModel(api)
            val offers = model[Setting.Offers]
            val suggestions = model.suggestions
            offers.show()
            suggestions.show()
            offers.awaitConfirmed(true)
            suggestions.awaitConfirmed(false)

            fixture.readStatus = 503
            fixture.sourcesReadStatus = 404
            withGate(attach = { gate -> fixture.beforeSourcesReadResponse = gate::block }) { gate ->
                model.refresh()
                gate.awaitStarted()
                val stale = suggestions.state.first { it.readFailed }
                assertTrue(stale.canChoose)
                gate.release.countDown()
                val _ = offers.state.first { it.readFailed }
                assertTrue(suggestions.state.value.hidden)
                assertNull(suggestions.state.value.confirmed)
            }
        }

    @Test
    fun aForbiddenSaveDropsTheRefreshQueuedDuringTheWrite() =
        withProactive({ sourceWriteStatus = 403 }) { api, fixture ->
            val offers = coroutineScope {
                val model = proactiveModel(api, scope = this)
                val row = model[Setting.Offers]
                row.show()
                row.awaitConfirmed(true)
                withGate(
                    attach = { gate -> fixture.beforeSourceWriteResponse = { gate.block() } },
                ) { gate ->
                    row.choose(false)
                    gate.awaitStarted()
                    model.refresh()
                }
                row
            }
            assertNull(offers.state.value.confirmed)
            assertFalse(offers.state.value.canChoose)
            assertEquals(listOf(Setting.Offers to false), fixture.writes)
            assertEquals(listOf("feed-sources"), fixture.reads)
        }

    @Test
    fun aDeniedSaveKeepsOnlyTheRefreshStillNeededByAnotherRow() {
        for (shared in listOf(false, true)) {
            withProactive({ sourceWriteStatus = 404 }) { api, fixture ->
                val model = coroutineScope {
                    val model = proactiveModel(api, scope = this)
                    val offers = model[Setting.Offers]
                    offers.show()
                    offers.awaitConfirmed(true)
                    if (shared) {
                        model[Setting.WhatsNew].show()
                        model[Setting.WhatsNew].awaitConfirmed(true)
                    }
                    withGate(
                        attach = { gate -> fixture.beforeSourcesReadResponse = gate::block },
                    ) { gate ->
                        model.refresh()
                        gate.awaitStarted()
                        fixture.whatsNew = false
                        model.refresh()
                        offers.choose(false)
                        val _ = offers.state.first { it.choice == null }
                    }
                    model
                }
                assertNull(model[Setting.Offers].state.value.confirmed)
                if (shared) assertEquals(false, model[Setting.WhatsNew].state.value.enabled)
                assertEquals(if (shared) 3 else 2, fixture.reads.count { it == "feed-sources" })
            }
        }
    }

    private fun withRateLimitedSources(
        exercise:
            suspend TestScope.(ChatListApiFixture, ProactiveSettingsModel) -> ProactiveSettingOwner,
    ) = withProactive { api, fixture ->
        val model = proactiveModel(api)
        val offers = model[Setting.Offers]
        val whatsNew = model[Setting.WhatsNew]
        offers.show()
        offers.awaitConfirmed(true)
        model.hidePage()

        val requests = CopyOnWriteArrayList<Long>()
        withGate(
            attach = { first ->
                api.interceptCommandPath("/api/feed/sources", "GET") {
                    requests += testScheduler.currentTime
                    if (requests.size == 1) first.block()
                    errorResponse("RATE_LIMITED", "Slow down", 429).setHeader("Retry-After", "9")
                }
            },
        ) { first ->
            val started = testScheduler.currentTime
            runStep {
                whatsNew.show()
                offers.show()
            }
            first.awaitStarted()
            val rejoined = exercise(api, model)
            runCurrent()
            val released = testScheduler.currentTime
            first.release.countDown()
            val _ = whatsNew.state.first { it.readFailed }
            val _ = rejoined.state.first { it.readFailed }
            assertEquals(listOf(started, released + 9_000, released + 18_000), requests)
            assertEquals(listOf(Setting.Offers to false), fixture.writes)
            assertEquals(false, offers.state.value.enabled)
        }
    }

    @Test
    fun refreshTransferredToAWriteKeepsTheSharedRetryBudget() = withRateLimitedSources { _, model ->
        model.refresh()
        val offers = model[Setting.Offers]
        offers.choose(false)
        offers.awaitConfirmed(false)
        offers
    }

    @Test
    fun scheduleRetryAfterASourceWriteRejoinsTheActiveFeedRead() =
        withRateLimitedSources { api, model ->
            val retried = CompletableDeferred<Unit>()
            withGate(
                attach = { schedule ->
                    api.interceptCommandPath("/api/preferences/proactive-suggestions") {
                        if (schedule.started.count != 0L) {
                            schedule.block()
                            errorResponse("UNAVAILABLE", "Try again", 503)
                        } else {
                            retried.complete(Unit)
                            null
                        }
                    }
                },
            ) { schedule ->
                model.suggestions.show()
                schedule.awaitStarted()
                val offers = model[Setting.Offers]
                offers.choose(false)
                offers.awaitConfirmed(false)
                schedule.release.countDown()
                retried.await()
            }
            model.suggestions
        }

    @Test
    fun savingDuringTheLastRetryDoesNotReplayAnEarlierRefresh() =
        saveDuringLastRetry(refreshAfterDispatch = false)

    @Test
    fun savingDuringTheLastRetryPreservesARefreshAfterDispatch() =
        saveDuringLastRetry(refreshAfterDispatch = true)

    private fun saveDuringLastRetry(refreshAfterDispatch: Boolean) = withProactive { api, fixture ->
        val model = proactiveModel(api)
        val offers = model[Setting.Offers]
        offers.show()
        offers.awaitConfirmed(true)
        model.hidePage()

        val first = BlockingGate()
        val last = BlockingGate()
        val attempts = CopyOnWriteArrayList<Long>()
        api.interceptCommandPath("/api/feed/sources", "GET") {
            attempts += testScheduler.currentTime
            when (attempts.size) {
                1 -> first.block()
                3 -> last.block()
            }
            if (attempts.size > 3 && refreshAfterDispatch) null
            else errorResponse("RATE_LIMITED", "Slow down", 429).setHeader("Retry-After", "9")
        }
        releaseLatches(first.release, last.release) {
            val start = testScheduler.currentTime
            model.show()
            first.awaitStarted()
            model.refresh()
            first.release.countDown()
            last.awaitStarted()
            if (refreshAfterDispatch) {
                fixture.whatsNew = false
                model.refresh()
            }
            offers.choose(false)
            offers.awaitConfirmed(false)
            last.release.countDown()

            val other = model[Setting.WhatsNew]
            val expected = listOf(start, start + 9_000, start + 18_000)
            if (refreshAfterDispatch) {
                other.awaitConfirmed(false)
                model.suggestions.awaitConfirmed(false)
                assertEquals(expected + (start + 18_000), attempts)
            } else {
                val _ = other.state.first { it.readFailed }
                val _ = model.suggestions.state.first { it.readFailed }
                assertEquals(expected, attempts)
            }
            assertEquals(listOf(Setting.Offers to false), fixture.writes)
            assertEquals(false, offers.state.value.enabled)
        }
    }

    @Test
    fun lateRowSharesTheQueuedRefreshAfterTheLastRetryFails() =
        withProactive({ sourcesReadStatus = 429 }) { api, fixture ->
            val model = proactiveModel(api)
            val first = model[Setting.WhatsNew]
            val late = model[Setting.Offers]
            withGate(
                attach = { gate ->
                    fixture.beforeSourcesReadResponse = {
                        if (fixture.reads.size == 3) gate.block()
                    }
                },
            ) { gate ->
                runStep { first.show() }
                gate.awaitStarted()
                fixture.sourcesReadStatus = 200
                model.refresh()
                runStep { late.show() }
                gate.release.countDown()
                val settled = late.state.first { it.confirmed != null || it.readFailed }
                assertEquals(true, settled.enabled)
                first.awaitConfirmed(true)
                assertEquals(4, fixture.reads.count { it == "feed-sources" })
            }
        }

    @Test
    fun rowsJoiningAfterRefreshWaitForTheNewSnapshot() = withProactive { api, fixture ->
        val model = proactiveModel(api)
        val first = model[Setting.WhatsNew]
        val late = model[Setting.Offers]
        withGate(attach = { gate -> fixture.beforeSourcesReadResponse = gate::block }) { gate ->
            runStep { first.show() }
            gate.awaitStarted()
            fixture.whatsNew = false
            fixture.offers = false
            model.refresh()
            runStep { late.show() }
            gate.release.countDown()
            for (row in listOf(first, late)) {
                val initial = row.state.first { it.confirmed != null || it.readFailed }
                assertEquals(false, initial.enabled)
            }
            assertEquals(2, fixture.reads.count { it == "feed-sources" })
        }
    }

    @Test
    fun lateSourceRowsShareTheAttemptsAlreadyMadeDuringThisVisit() =
        withProactive({ sourcesReadStatus = 429 }) { api, fixture ->
            val model = proactiveModel(api)
            for (source in sources) {
                model[source].show()
                model[source].state.first { it.readFailed }
            }
            assertEquals(3, fixture.reads.count { it == "feed-sources" })

            fixture.sourcesReadStatus = 200
            model.refresh()
            for (source in sources) model[source].awaitConfirmed(true)
            assertEquals(4, fixture.reads.count { it == "feed-sources" })
        }

    @Test
    fun firstReadExhaustionLeavesTheSourcesUnknownUntilReopen() =
        withProactive({ sourcesReadStatus = 429 }) { api, fixture ->
            val model = proactiveModel(api)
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

    @Test
    fun coalescesOneSourceAndIgnoresSiblingValuesInTheLatePatchResponse() =
        withProactive { api, fixture ->
            val model = proactiveModel(api)
            val whatsNew = model[Setting.WhatsNew]
            val offers = model[Setting.Offers]
            val systemUpdates = model[Setting.SystemUpdates]
            withGate(
                attach = { gate ->
                    fixture.beforeSourceWriteResponse = {
                        if (it == Setting.WhatsNew) gate.block()
                    }
                },
            ) { gate ->
                model.show()
                whatsNew.awaitConfirmed(true)
                offers.awaitConfirmed(true)
                systemUpdates.awaitConfirmed(true)
                model.suggestions.awaitConfirmed(false)
                model.morningBrief.awaitConfirmed(false)

                whatsNew.choose(false)
                assertEquals(false, whatsNew.state.value.enabled)
                gate.awaitStarted()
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

                gate.release.signalAndAwait { whatsNew.awaitConfirmed(true) }
                assertEquals(false, offers.state.value.enabled)
                assertEquals(false, systemUpdates.state.value.enabled)
                assertEquals(true, model.suggestions.state.value.enabled)
                val expected =
                    listOf(
                        Setting.WhatsNew to false,
                        Setting.Offers to false,
                        Setting.SystemUpdates to false,
                        Setting.Suggestions to true,
                        Setting.MorningBrief to true,
                        Setting.WhatsNew to true,
                    )
                assertEquals(expected, fixture.writes)
                assertTrue(fixture.cardsEnabled)
                assertAllFalse(fixture.offers, fixture.systemUpdates)
            }
        }

    @Test
    fun aHeldPreWriteReadCannotReplaceTheConfirmation() = withProactive { api, fixture ->
        val file = temporary.newFolder().resolve("settings.preferences_pb")
        val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
        val model = proactiveModel(api, cache)
        val offers = model[Setting.Offers]
        model.show()
        for (source in sources) model[source].awaitConfirmed(true)
        model.suggestions.awaitConfirmed(false)
        withGate(attach = { gate -> fixture.beforeSourcesReadResponse = gate::block }) { gate ->
            fixture.systemUpdates = false
            model.refresh()
            gate.awaitStarted()
            offers.choose(false)
            offers.awaitConfirmed(false)
            gate.release.countDown()
            model[Setting.SystemUpdates].awaitConfirmed(false)
            assertEquals(false, offers.state.value.enabled)
            val saved =
                cache.load(api.identity, Setting.Offers.cacheKey, ProactivePreference.serializer())
            assertEquals(offers.state.value.confirmed, saved?.value)
            assertEquals(2, fixture.reads.count { it == "feed-sources" })
        }
    }

    @Test
    fun rowJoiningAfterAWriteWaitsForAPostWriteSnapshot() = withProactive { api, fixture ->
        val model = proactiveModel(api)
        val offers = model[Setting.Offers]
        val late = model[Setting.SystemUpdates]
        offers.show()
        offers.awaitConfirmed(true)
        withGate(attach = { gate -> fixture.beforeSourcesReadResponse = gate::block }) { gate ->
            model.refresh()
            gate.awaitStarted()
            offers.choose(false)
            offers.awaitConfirmed(false)
            fixture.systemUpdates = false
            runStep { late.show() }
            gate.release.countDown()
            val result = late.state.first { it.confirmed != null || it.readFailed }
            assertEquals(false, result.enabled)
            assertEquals(false, offers.state.value.enabled)
            assertEquals(3, fixture.reads.count { it == "feed-sources" })
        }
    }

    @Test
    fun confirmedCacheReopensWhileReadingAndIsIsolatedByMemberAndWorkspace() =
        withProactive({ offers = false }) { api, fixture ->
            val file = temporary.newFolder().resolve("settings.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
            val original = proactiveModel(api, cache)
            original.show()
            original[Setting.Offers].awaitConfirmed(false)
            original.leaveSettings()

            fixture.offers = true
            withGate(3, { gate -> fixture.beforeSourcesReadResponse = gate::block }) { gate ->
                val reopened = proactiveModel(api, cache)
                val otherWorkspace =
                    proactiveModel(api, cache, api.identity.copy(workspaceId = "other"))
                val otherMember = proactiveModel(api, cache, api.identity.copy(userId = "other"))
                reopened.show()
                otherWorkspace.show()
                otherMember.show()
                gate.awaitStarted()
                val offers = reopened[Setting.Offers]
                offers.awaitConfirmed(false)
                assertTrue(offers.state.value.canChoose)
                assertNull(otherWorkspace[Setting.Offers].state.value.enabled)
                assertNull(otherMember[Setting.Offers].state.value.enabled)
                assertNull(
                    cache.load(
                        api.identity.copy(authorizationScope = "other"),
                        Setting.Offers.cacheKey,
                        ProactivePreference.serializer(),
                    ),
                )

                gate.release.signalAndAwait { offers.awaitConfirmed(true) }
                otherWorkspace[Setting.Offers].awaitConfirmed(true)
                otherMember[Setting.Offers].awaitConfirmed(true)
            }
        }

    private val sources = listOf(Setting.WhatsNew, Setting.Offers, Setting.SystemUpdates)
}

class ProactiveFeedAccessTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun deniedRefreshRevokesSuggestionsStillWaitingOnThePreviousSchedule() =
        withProactive { api, fixture ->
            val model = proactiveModel(api)
            val offers = model[Setting.Offers]
            val suggestions = model.suggestions
            offers.show()
            suggestions.show()
            offers.awaitConfirmed(true)
            suggestions.awaitConfirmed(false)

            withGate(attach = { fixture.beforeSuggestionsReadResponse = it::block }) { schedule ->
                fixture.offers = false
                model.refresh()
                schedule.awaitStarted()
                offers.awaitConfirmed(false)

                // The older schedule is still held when the next feed read loses access.
                fixture.sourcesReadStatus = 403
                model.refresh()
                val _ = offers.state.first { it.readFailed }
                assertTrue(suggestions.state.value.hidden)
                assertNull(suggestions.state.value.confirmed)
                suggestions.choose(true)
                assertNull(suggestions.state.value.choice)
            }
        }

    @Test
    fun anEarlierFeedFailureCannotMaskScheduleAccessLoss() = withProactive { api, fixture ->
        val model = proactiveModel(api)
        val suggestions = model.suggestions
        suggestions.show()
        suggestions.awaitConfirmed(false)

        fixture.suggestionsEligible = false
        fixture.sourcesReadStatus = 400
        withGate(attach = { fixture.beforeSuggestionsReadResponse = it::block }) { schedule ->
            model.refresh()
            schedule.awaitStarted()
            val stale = suggestions.state.first { it.readFailed }
            assertTrue(stale.canChoose)
        }
        val denied = suggestions.state.first { it.hidden }
        assertNull(denied.confirmed)
    }

    @Test fun failedSaveCannotRestoreARevokedSource() = checkSaveDuringDenial(400)

    @Test fun successfulSaveSupersedesAnOlderFeedDenial() = checkSaveDuringDenial(200)

    @Test
    fun queuedRefreshPreservesASaveNewerThanTheDeniedFeedRead() {
        for (status in listOf(403, 404)) checkQueuedRefresh(status, keepSave = true)
    }

    @Test
    fun sessionLossRevokesTheSaveEvenWithAQueuedRefresh() =
        checkQueuedRefresh(401, keepSave = false)

    @Test
    fun denialOfTheDispatchedTrailingReadRevokesTheSave() =
        checkQueuedRefresh(200, keepSave = false)

    @Test
    fun feedDispatchedAfterASaveRevokesItEvenIfTheRefreshStartedEarlier() =
        withProactive { api, fixture ->
            val file = temporary.newFolder().resolve("settings.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
            suspend fun cachedOffers() =
                cache.load(api.identity, Setting.Offers.cacheKey, ProactivePreference.serializer())
            val token = SuspendGate()
            var holdNext = false
            withControlledToken(
                token = {
                    if (holdNext) {
                        holdNext = false
                        token.hold()
                    }
                    "fixture-token"
                },
                identity = api.identity,
                cache = cache,
            ) { model ->
                val offers = model[Setting.Offers]
                val other = model[Setting.WhatsNew]
                offers.show()
                other.show()
                offers.awaitConfirmed(true)
                other.awaitConfirmed(true)

                fixture.sourcesReadStatus = 403
                holdNext = true
                completeOnExit(token.release) {
                    model.refresh()
                    token.started.await()
                    offers.choose(false)
                    offers.awaitConfirmed(false)
                    assertEquals(false, cachedOffers()?.value?.enabled)
                    assertEquals(1, fixture.reads.size)
                    model.refresh()
                }

                val _ = other.state.first { it.readFailed }
                assertTrue(offers.state.value.readFailed)
                assertFalse(offers.state.value.canChoose)
                assertNull(cachedOffers())
                assertEquals(2, fixture.reads.size)
                assertEquals(listOf(Setting.Offers to false), fixture.writes)
            }
        }

    private fun checkQueuedRefresh(heldStatus: Int, keepSave: Boolean) =
        withProactive { api, fixture ->
            val file = temporary.newFolder().resolve("settings.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
            suspend fun cached(setting: Setting) =
                cache.load(api.identity, setting.cacheKey, ProactivePreference.serializer())?.value

            val model = coroutineScope {
                val model = proactiveModel(api, cache, scope = this)
                val offers = model[Setting.Offers]
                val other = model[Setting.WhatsNew]
                offers.show()
                other.show()
                offers.awaitConfirmed(true)
                other.awaitConfirmed(true)

                fixture.sourcesReadStatus = heldStatus
                withGate(attach = { fixture.beforeSourcesReadResponse = it::block }) { feed ->
                    model.refresh()
                    feed.awaitStarted()
                    offers.choose(false)
                    offers.awaitConfirmed(false)
                    assertEquals(false, cached(Setting.Offers)?.enabled)

                    // The held response is already built. Only a trailing GET can see this denial.
                    fixture.sourcesReadStatus = 403
                    model.refresh()
                }
                model
            }

            val offers = model[Setting.Offers].state.value
            val expected = if (keepSave) false else null
            assertEquals(expected, offers.enabled)
            assertEquals(keepSave, offers.canChoose)
            assertEquals(!keepSave, offers.readFailed)
            assertEquals(expected, cached(Setting.Offers)?.enabled)
            val other = model[Setting.WhatsNew].state.value
            assertTrue(other.readFailed)
            assertNull(other.confirmed)
            assertNull(cached(Setting.WhatsNew))
            assertEquals(
                if (heldStatus == 200) 3 else 2,
                fixture.reads.count { it == "feed-sources" },
            )
            assertEquals(listOf(Setting.Offers to false), fixture.writes)
        }

    @Test
    fun denialStopsANewerEditWaitingForATokenBeforeItsFirstAttemptOrRetry() {
        for (retry in listOf(false, true)) {
            withProactive { api, fixture ->
                val file = temporary.newFolder().resolve("settings.preferences_pb")
                val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
                val token = SuspendGate()
                val expected = buildList {
                    add(Setting.Offers to false)
                    if (retry) add(Setting.Offers to true)
                }
                withControlledToken(
                    token = {
                        if (fixture.writes.size == expected.size) token.hold()
                        "fixture-token"
                    },
                    identity = api.identity,
                    cache = cache,
                    onSessionFailure = {
                        if (!retry || (it as? ApiFailure.Http)?.status != 429) throw it
                    },
                ) { model ->
                    val offers = model[Setting.Offers]
                    val other = model[Setting.WhatsNew]
                    offers.show()
                    other.show()
                    offers.awaitConfirmed(true)
                    other.awaitConfirmed(true)

                    val feed = BlockingGate()
                    fixture.sourcesReadStatus = 403
                    fixture.beforeSourcesReadResponse = feed::block
                    releaseLatches(feed.release) {
                        completeOnExit(token.release) {
                            model.refresh()
                            feed.awaitStarted()
                            offers.choose(false)
                            offers.awaitConfirmed(false)
                            if (retry) fixture.sourceWriteStatus = 429
                            offers.choose(true)
                            token.started.await()
                            model.refresh()
                            feed.release.signalAndAwait { other.state.first { it.readFailed } }
                            assertEquals(false, offers.state.value.enabled)
                            fixture.sourceWriteStatus = 200
                        }
                    }
                }
                assertEquals(expected, fixture.writes)
                assertEquals(2, fixture.reads.size)
                val saved =
                    cache.load(
                        api.identity,
                        Setting.Offers.cacheKey,
                        ProactivePreference.serializer(),
                    )
                assertEquals(false, saved?.value?.enabled)
            }
        }
    }

    @Test
    fun keepingASavedValueDoesNotKeepRetriesForANewerEdit() = withProactive { api, fixture ->
        val offers = coroutineScope {
            val model = proactiveModel(api, scope = this)
            val row = model[Setting.Offers]
            val other = model[Setting.WhatsNew]
            row.show()
            other.show()
            row.awaitConfirmed(true)
            other.awaitConfirmed(true)

            val feed = BlockingGate()
            val edit = BlockingGate()
            fixture.sourcesReadStatus = 403
            fixture.beforeSourcesReadResponse = feed::block
            releaseLatches(feed.release, edit.release) {
                model.refresh()
                feed.awaitStarted()
                row.choose(false)
                row.awaitConfirmed(false)

                fixture.sourceWriteStatus = 429
                fixture.beforeSourceWriteResponse = { edit.block() }
                row.choose(true)
                edit.awaitStarted()
                model.refresh()
                feed.release.signalAndAwait { other.state.first { it.readFailed } }
                assertNull(row.state.value.choice)
            }
            row
        }
        assertEquals(false, offers.state.value.enabled)
        assertEquals(listOf(Setting.Offers to false, Setting.Offers to true), fixture.writes)
        assertEquals(2, fixture.reads.count { it == "feed-sources" })
    }

    @Test
    fun feedDenialStopsSaveRetriesAndTheRefreshQueuedBehindTheSave() =
        withProactive({ sourceWriteStatus = 429 }) { api, fixture ->
            val offers = coroutineScope {
                val model = proactiveModel(api, scope = this)
                val row = model[Setting.Offers]
                val other = model[Setting.WhatsNew]
                row.show()
                other.show()
                row.awaitConfirmed(true)
                other.awaitConfirmed(true)
                withGate(
                    attach = { save -> fixture.beforeSourceWriteResponse = { save.block() } },
                ) { save ->
                    row.choose(false)
                    save.awaitStarted()
                    fixture.sourcesReadStatus = 403
                    model.refresh()
                    val _ = other.state.first { it.readFailed }
                    fixture.sourcesReadStatus = 200
                }
                row
            }
            assertNull(offers.state.value.choice)
            assertNull(offers.state.value.confirmed)
            assertEquals(listOf(Setting.Offers to false), fixture.writes)
            assertEquals(2, fixture.reads.count { it == "feed-sources" })
        }

    private fun checkSaveDuringDenial(status: Int) {
        for (saveFirst in listOf(false, true)) {
            withProactive({ sourceWriteStatus = status }) { api, fixture ->
                val offers = coroutineScope {
                    val model = proactiveModel(api, scope = this)
                    val row = model[Setting.Offers]
                    val other = model[Setting.WhatsNew]
                    row.show()
                    other.show()
                    row.awaitConfirmed(true)
                    other.awaitConfirmed(true)

                    val feed = BlockingGate()
                    val save = BlockingGate()
                    fixture.sourcesReadStatus = 404
                    fixture.beforeSourcesReadResponse = feed::block
                    fixture.beforeSourceWriteResponse = { save.block() }
                    releaseLatches(feed.release, save.release) {
                        model.refresh()
                        feed.awaitStarted()
                        row.choose(false)
                        save.awaitStarted()
                        if (saveFirst) {
                            save.release.signalAndAwait { row.state.first { it.choice == null } }
                        } else {
                            row.choose(true)
                            assertEquals(true, row.state.value.pending)
                        }
                        feed.release.signalAndAwait { other.state.first { it.readFailed } }
                        if (!saveFirst) {
                            assertNull(row.state.value.enabled)
                            assertNull(row.state.value.choice)
                        }
                    }
                    row
                }
                val settled = offers.state.value
                if (status == 200) assertEquals(false, settled.confirmed?.enabled)
                else assertFalse(settled.canChoose)
                assertEquals(listOf(Setting.Offers to false), fixture.writes)
                assertEquals(2, fixture.reads.count { it == "feed-sources" })
            }
        }
    }
}

class ProactiveSuggestionsRefreshTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun failedScheduleRefreshKeepsOnlyTheLastConfirmedPair() = withProactive { api, fixture ->
        val file = temporary.newFolder().resolve("settings.preferences_pb")
        val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
        val model = proactiveModel(api, cache)
        val suggestions = model.suggestions
        val whatsNew = model[Setting.WhatsNew]
        suggestions.show()
        whatsNew.show()
        val original = checkNotNull(suggestions.awaitConfirmed(false).confirmed)
        whatsNew.awaitConfirmed(true)

        val feed = BlockingGate()
        val schedule = BlockingGate()
        val retry = BlockingGate()
        fixture.beforeSourcesReadResponse = feed::block
        fixture.beforeSuggestionsReadResponse = schedule::block
        releaseLatches(feed.release, schedule.release, retry.release) {
            model.refresh()
            feed.awaitStarted()
            schedule.awaitStarted()
            fixture.cardsEnabled = true
            fixture.whatsNew = false
            fixture.readStatus = 503
            fixture.beforeSuggestionsReadResponse = retry::block
            model.refresh()
            feed.release.countDown()
            schedule.release.countDown()
            retry.awaitStarted()
            whatsNew.awaitConfirmed(false)
            assertEquals(original, suggestions.state.value.confirmed)
        }

        val failed = suggestions.state.first { it.readFailed }
        assertEquals(original, failed.confirmed)
        assertEquals(
            original,
            cache
                .load(api.identity, Setting.Suggestions.cacheKey, ProactivePreference.serializer())
                ?.value,
        )
        assertEquals(3, fixture.reads.count { it == "feed-sources" })
        assertEquals(5, fixture.reads.count { it == "suggestions" })
    }

    @Test
    fun resumingDuringASavePairsTheNewFeedWithANewSchedule() = withProactive { api, fixture ->
        val suggestions = coroutineScope {
            val model = proactiveModel(api, scope = this)
            val offers = model[Setting.Offers]
            model.show()
            offers.awaitConfirmed(true)
            model.suggestions.awaitConfirmed(false)

            val save = BlockingGate()
            val feed = BlockingGate()
            val schedule = BlockingGate()
            fixture.beforeSourceWriteResponse = { save.block() }
            fixture.beforeSourcesReadResponse = feed::block
            fixture.beforeSuggestionsReadResponse = schedule::block
            releaseLatches(save.release, feed.release, schedule.release) {
                offers.choose(false)
                save.awaitStarted()
                model.hidePage()
                model.show()
                feed.awaitStarted()
                schedule.awaitStarted()
                // The old GETs saw both channels off. The next pair sees both on.
                fixture.cardsEnabled = true
                fixture.suggestionsEnabled = true
                save.release.signalAndAwait { offers.awaitConfirmed(false) }
            }
            model.suggestions
        }
        val settled = suggestions.state.value
        assertEquals(true, settled.confirmed?.enabled)
        assertEquals(true, settled.confirmed?.cardsEnabled)
        assertFalse(settled.readFailed)
        assertEquals(3, fixture.reads.count { it == "feed-sources" })
        assertEquals(3, fixture.reads.count { it == "suggestions" })
        assertEquals(listOf(Setting.Offers to false), fixture.writes)
    }
}
