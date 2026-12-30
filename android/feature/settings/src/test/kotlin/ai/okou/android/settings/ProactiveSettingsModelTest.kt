@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.httpError
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.ProactiveSetting as Setting
import ai.okou.android.settings.SettingsNotice as Notice
import androidx.datastore.core.Serializer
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
    block: suspend TestScope.(SettingsTestApi, ProactiveSettingsApiFixture) -> Unit,
) {
    val fixture = ProactiveSettingsApiFixture().apply(configure)
    runSettingsApiTest(fixture::respond) { api -> block(api, fixture) }
}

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
    api: SettingsTestApi,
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
                runCurrent()
                assertTrue(notices.value.isEmpty())
            }
        }

    @Test
    fun write403EvictsMemoryAndDiskCacheForAllFiveSettings() = withProactive { api, fixture ->
        try {
            val cache = settingsCache(temporary)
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

    @Test
    fun proactiveSettingsPersistedCacheUsesInjectedWallClock() = withProactive { api, _ ->
        val cache = settingsCache(temporary)
        val fixed = 1_700_000_000_456L
        val model = proactiveModel(api, cache, nowMillis = { fixed })
        model.show()
        val _ = model.morningBrief.state.first { it.confirmed != null }
        val actual =
            cache
                .load(api.identity, Setting.MorningBrief.cacheKey, ProactivePreference.serializer())
                ?.readAt
        assertEquals(fixed, actual)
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
            held.complete(Unit)
            advanceUntilIdle()
            val afterDenial = model[Setting.SystemUpdates]
            runStep { afterDenial.show() }
            assertTrue(afterDenial.state.value.readFailed)
            assertEquals(1, attempts)
            assertTrue(first.state.value.readFailed)
            assertTrue(late.state.value.readFailed)
        }
    }

    @Test
    fun aQueuedRefreshSharesTheLastFailedFeedAttemptAcrossRows() = runTest {
        val last = SuspendGate()
        val attempts = mutableListOf<Long>()
        withControlledToken({
            attempts += testScheduler.currentTime
            if (attempts.size == 3) last.hold()
            throw httpError(429, retryAfter = 9)
        }) { model ->
            val offers = model[Setting.Offers]
            val updates = model[Setting.SystemUpdates]
            completeOnExit(last.release) {
                offers.show()
                last.started.await()
                updates.show()
                model.refresh()
            }
            advanceUntilIdle()
            assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
            assertTrue(offers.state.value.readFailed)
            assertTrue(updates.state.value.readFailed)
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
        fixture.sourcesReadOverride = {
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
    fun aHeldPreWriteReadCannotReplaceTheConfirmation() = withProactive { api, fixture ->
        val cache = settingsCache(temporary)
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
            val cache = settingsCache(temporary)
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
            val cache = settingsCache(temporary)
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
                val cache = settingsCache(temporary)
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
        val cache = settingsCache(temporary)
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
