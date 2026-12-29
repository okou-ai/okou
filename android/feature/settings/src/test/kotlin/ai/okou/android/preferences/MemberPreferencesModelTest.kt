@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.preferences

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.preferences.MemberColorTheme as ColorTheme
import ai.okou.android.preferences.MemberTheme as Theme
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import java.io.IOException
import java.util.Locale
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

private fun testPreferences() =
    MemberPreferences(
        timezone = "UTC",
        locale = MemberLocale.EN_US,
        supportedLocales = MemberLocale.entries,
        theme = Theme.SYSTEM,
        colorTheme = ColorTheme.DEFAULT,
    )

private fun badRequestError() = httpError(400, "BAD_REQUEST")

private fun patch(
    timezone: String? = null,
    theme: Theme? = null,
    colorTheme: ColorTheme? = null,
    locale: MemberLocale? = null,
) = MemberPreferencesUpdate(timezone, locale, theme, colorTheme)

private class PreferencesService(private val now: () -> Long) : MemberPreferencesService {
    var stored = testPreferences()
    val requests = mutableListOf<MemberPreferencesUpdate>()
    val readTimes = mutableListOf<Long>()
    val writeTimes = mutableListOf<Long>()
    val reads: Int
        get() = readTimes.size

    var load: suspend () -> MemberPreferences = { stored }
    private val defaultWrite: suspend (MemberPreferencesUpdate) -> MemberPreferences = ::persist
    var write: suspend (MemberPreferencesUpdate) -> MemberPreferences = defaultWrite

    fun persist(request: MemberPreferencesUpdate): MemberPreferences {
        stored =
            stored.copy(
                theme = request.theme ?: stored.theme,
                colorTheme = request.colorTheme ?: stored.colorTheme,
                locale = request.locale ?: stored.locale,
                timezone = request.timezone ?: stored.timezone,
            )
        return stored
    }

    fun resetWrite() {
        write = defaultWrite
    }

    fun loseWriteResponse() {
        write = { request ->
            val _ = persist(request)
            throw IOException("response lost")
        }
    }

    fun updateStored(transform: MemberPreferences.() -> MemberPreferences) {
        stored = stored.transform()
    }

    fun holdLoad() =
        CompletableDeferred<Unit>().also { gate ->
            load = {
                gate.await()
                stored
            }
        }

    fun holdWrite(
        predicate: (MemberPreferencesUpdate) -> Boolean = { true },
        onMatch: suspend (MemberPreferencesUpdate) -> MemberPreferences = ::persist,
    ) =
        CompletableDeferred<Unit>().also { gate ->
            write = { update ->
                if (predicate(update)) {
                    gate.await()
                    onMatch(update)
                } else persist(update)
            }
        }

    fun holdFirstNonCancellableLoad(onFirst: () -> MemberPreferences): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        var held = false
        load = {
            if (!held) {
                held = true
                withContext(NonCancellable) { gate.await() }
                onFirst()
            } else stored
        }
        return gate
    }

    fun failWithConflict(
        predicate: (MemberPreferencesUpdate) -> Boolean = { true },
        before: suspend () -> Unit = {},
    ) {
        write = { request ->
            if (predicate(request)) {
                before()
                val _ = persist(request)
                throw httpError(409, "CONFLICT")
            } else persist(request)
        }
    }

    override suspend fun preferences(): MemberPreferences {
        readTimes += now()
        return load()
    }

    override suspend fun updatePreferences(update: MemberPreferencesUpdate): MemberPreferences {
        requests += update
        writeTimes += now()
        return write(update)
    }
}

private class PreferencesEnv(
    private val scope: TestScope,
    val model: MemberPreferencesModel,
    val api: PreferencesService,
    val store: ViewModelStore,
) {
    val state
        get() = model.uiState.value

    val currentTime
        get() = scope.currentTime

    val testScheduler
        get() = scope.testScheduler

    fun advanceTimeBy(ms: Long) = scope.advanceTimeBy(ms)

    inline fun runStep(action: () -> Unit) {
        action()
        runCurrent()
    }

    fun runCurrent() = scope.runCurrent()

    fun advance(ms: Long) {
        scope.advanceTimeBy(ms)
        scope.runCurrent()
    }

    fun refresh() {
        model.refresh()
        runCurrent()
    }

    fun pickTimezone(timezone: String, missingOnServer: Boolean = false) {
        model.selectTimezone(timezone, missingOnServer)
        runCurrent()
    }

    fun pickLocale(locale: MemberLocale) {
        model.selectLocale(locale)
        runCurrent()
    }

    fun complete(gate: CompletableDeferred<Unit>) {
        val _ = gate.complete(Unit)
        runCurrent()
    }

    fun closeSettings() {
        model.showSettings(false)
        runCurrent()
    }

    fun openForegroundSettings() {
        model.foreground(true)
        model.showSettings(true)
    }

    fun triggerTimezoneConflict(timezone: String) {
        api.failWithConflict()
        pickTimezone(timezone)
    }

    fun holdTimezoneConflict(timezone: String) =
        CompletableDeferred<Unit>().also { gate ->
            api.failWithConflict(predicate = { it.timezone == timezone }) { gate.await() }
            pickTimezone(timezone)
        }

    fun assertStatus(expected: PreferenceStatus) = assertEquals(expected, state.status)

    fun assertReadyTimezone(timezone: String) {
        assertStatus(PreferenceStatus.Ready)
        assertEquals(timezone, state.timezone)
        assertNull(state.pending)
    }

    fun assertNotice(
        keptAppearance: Boolean? = null,
        rolledBack: Boolean? = null,
        timezoneOnly: Boolean? = null,
    ) {
        val notice = model.notices.value.single()
        if (keptAppearance != null) assertEquals(keptAppearance, notice.keptAppearance)
        if (rolledBack != null) assertEquals(rolledBack, notice.rolledBack)
        if (timezoneOnly != null) assertEquals(timezoneOnly, notice.timezoneOnly)
    }

    fun assertReadTimes(vararg times: Long) = assertEquals(times.toList(), api.readTimes)

    fun assertWriteTimes(vararg times: Long) = assertEquals(times.toList(), api.writeTimes)

    fun assertTimezoneRequests(vararg zones: String) =
        assertEquals(zones.toList(), api.requests.map { it.timezone })
}

class PreferencesMappingTest {
    @Test
    fun initialLocaleMapsChineseScriptsAndFallbacks() {
        assertEquals("zh-Hans", MemberLocale.ZH_HANS.languageTag())
        assertEquals("zh-Hant", MemberLocale.ZH_HANT.languageTag())
        assertEquals("pt-BR", MemberLocale.PT_BR.languageTag())
        assertEquals("id-ID", MemberLocale.ID_ID.languageTag())
        assertEnumBijection(Theme.entries, OkouThemeMode.entries, Theme::toUiThemeMode)
        assertEnumBijection(
            ColorTheme.entries,
            OkouColorPalette.entries,
            ColorTheme::toUiColorPalette,
        )
        for ((tag, expected) in
            listOf(
                "zh-Hans-CN" to MemberLocale.ZH_HANS,
                "zh-Hans-TW" to MemberLocale.ZH_HANS,
                "zh-TW" to MemberLocale.ZH_HANT,
                "zh-HK" to MemberLocale.ZH_HANT,
                "id-ID" to MemberLocale.ID_ID,
                "sv-SE" to MemberLocale.EN_US,
            )) assertEquals(expected, initialLocale(Locale.forLanguageTag(tag)))
    }

    private fun <A : Enum<A>, B : Enum<B>> assertEnumBijection(
        source: List<A>,
        target: List<B>,
        map: (A) -> B,
    ) {
        val mapped = source.map(map)
        assertEquals(target.size, source.size)
        assertEquals(target.toSet(), mapped.toSet())
        assertEquals(source.map { it.name }, mapped.map { it.name })
    }
}

class MemberPreferencesDebugRunTest {
    @Test
    fun returningDuringADebugWriteReadsTheLatestCutoffAfterTheReply() = check {
        openForegroundSettings()
        val first = Instant.parse("2030-01-02T12:05:00Z")
        val latest = first + 5.minutes
        val reply = api.stored.copy(debugRunUntil = first)
        val gate = api.holdWrite { reply }
        runStep { model.enableDebugRun(DebugRunDuration.FiveMinutes) }
        model.stopDebugRunRefresh()
        model.foreground(false)
        api.updateStored { copy(debugRunUntil = latest) }
        model.foreground(true)
        runStep { model.refreshDebugRun() }
        assertEquals(0, api.reads)
        assertTrue(state.busy)

        complete(gate)
        assertEquals(latest, state.confirmed.debugRunUntil)
        assertEquals(1, api.reads)
        assertEquals(DebugRunDuration.FiveMinutes, api.requests.single().debugRunDuration)
        assertFalse(state.busy)
    }

    @Test
    fun lostDebugResponseReadsBackWithoutReplayingOrLosingLaterEdits() = check {
        openForegroundSettings()
        val until = Instant.parse("2030-01-02T12:05:00Z")
        val gate =
            api.holdWrite(predicate = { it.debugRunDuration != null }) {
                api.updateStored { copy(debugRunUntil = until) }
                throw IOException("lost response")
            }
        runStep { model.enableDebugRun(DebugRunDuration.OneHour) }
        runStep { model.refreshDebugRun() }
        runStep { model.selectTheme(Theme.DARK) }
        complete(gate)
        assertEquals(1, api.reads)
        assertEquals(until, state.confirmed.debugRunUntil)
        assertEquals(Theme.DARK, state.confirmed.theme)
        val expected = listOf(DebugRunDuration.OneHour, null)
        assertEquals(expected, api.requests.map { it.debugRunDuration })
        assertTrue(model.notices.value.single().debugRunUnconfirmed)
    }

    @Test
    fun leavingDeveloperOptionsDropsQueuedAndNotYetStartedReads() = check {
        openForegroundSettings()
        val gate = api.holdWrite()
        runStep { model.selectTheme(Theme.DARK) }
        runStep { model.refreshDebugRun() }
        model.stopDebugRunRefresh()
        complete(gate)
        assertEquals(Theme.DARK, state.confirmed.theme)
        runStep {
            model.refreshDebugRun()
            model.stopDebugRunRefresh()
        }
        assertEquals(0, api.reads)
        assertFalse(state.busy)

        runStep { model.refreshDebugRun() }
        assertEquals(1, api.reads)
        assertFalse(state.busy)
    }

    @Test
    fun queuedCutoffReadWaitsForTheDuePreferenceRetry() = check {
        openForegroundSettings()
        api.write = { update ->
            if (api.requests.size == 1) throw httpError(429, retryAfter = 10)
            api.persist(update)
        }
        runStep { model.selectTheme(Theme.DARK) }
        val gate = api.holdLoad()
        runStep { model.refreshDebugRun() }
        advance(10_000)
        assertWriteTimes(0L, 10_000L)
        assertEquals(Theme.DARK, state.confirmed.theme)
        assertEquals(1, api.reads)
        complete(gate)
        assertFalse(state.busy)
    }

    @Test
    fun pausingDuringAnUnconfirmedTapKeepsTheConfirmationRead() = check {
        openForegroundSettings()
        val until = Instant.parse("2030-01-02T12:05:00Z")
        api.write = {
            api.updateStored { copy(debugRunUntil = until) }
            throw IOException("lost response")
        }
        val gate = api.holdLoad()
        runStep { model.enableDebugRun(DebugRunDuration.OneHour) }
        runStep {
            model.foreground(false)
            model.stopDebugRunRefresh()
        }
        assertEquals(DebugRunDuration.OneHour, state.savingDebugRun)
        complete(gate)
        assertEquals(until, state.confirmed.debugRunUntil)
        assertEquals(DebugRunDuration.OneHour, api.requests.single().debugRunDuration)
        assertEquals(1, api.reads)
        assertFalse(state.busy)
    }

    @Test
    fun clearedOwnerCannotPublishALateDebugDeadline() = check {
        val gate = CompletableDeferred<Unit>()
        api.write = {
            withContext(NonCancellable) { gate.await() }
            api.stored.copy(debugRunUntil = Instant.parse("2030-01-02T12:05:00Z"))
        }
        runStep { model.enableDebugRun(DebugRunDuration.OneDay) }
        store.clear()
        complete(gate)
        assertNull(state.confirmed.debugRunUntil)
        assertNull(model.pendingForWorkspaceRestore())
        assertTrue(model.notices.value.isEmpty())
    }
}

class MemberPreferencesModelTest {
    @Test
    fun preferenceRefreshKeepsConfirmedDataThroughTwoRetries() = check {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val confirmed = state.confirmed
        api.load = { throw httpError(503, retryAfter = if (api.reads == 1) 0L else null) }
        val started = currentTime
        refresh()
        assertReadTimes(started, started)
        advanceTimeBy(3_000)
        assertReadTimes(started, started)
        assertStatus(PreferenceStatus.Refreshing)
        assertEquals(confirmed, state.confirmed)

        runCurrent()
        assertReadTimes(started, started, started + 3_000)
        assertStatus(PreferenceStatus.RefreshFailed)
        assertEquals(confirmed, state.confirmed)
        advanceTimeBy(60_000)
        assertEquals(3, api.reads)

        api.load = { confirmed.copy(locale = MemberLocale.JA_JP) }
        refresh()
        assertEquals(MemberLocale.JA_JP, state.confirmed.locale)
    }

    @Test
    fun absentPaletteAndUnavailableSavedLocaleHaveDisplayDefaultsWithoutAWrite() =
        check({
            updateStored {
                copy(
                    colorTheme = null,
                    locale = MemberLocale.JA_JP,
                    supportedLocales = listOf(MemberLocale.EN_US),
                )
            }
        }) {
            runCurrent()
            assertEquals(ColorTheme.DEFAULT, state.colorTheme)
            assertEquals(MemberLocale.EN_US, state.locale)
            assertNull(state.confirmed.colorTheme)
            pickLocale(MemberLocale.ZH_HANT)
            assertTrue(api.requests.isEmpty())
            assertEquals(MemberLocale.JA_JP, api.stored.locale)
        }

    @Test
    fun missingServerTimezoneCanConfirmTheExistingLocalZone() = check {
        val timezone = state.timezone
        pickTimezone(timezone)
        assertTrue(api.requests.isEmpty())

        pickTimezone(timezone, missingOnServer = true)
        assertTimezoneRequests(timezone)
        assertEquals(timezone, state.confirmed.timezone)
        assertEquals(1L, state.timezoneConfirmation)
    }

    @Test
    fun rejectedTimezoneRestoresTheConfirmedValueAndAllowsAnotherSelection() = check {
        val confirmed = state.timezone
        api.write = { throw badRequestError() }
        model.selectTimezone("Asia/Tokyo")
        assertEquals("Asia/Tokyo", state.timezone)
        runCurrent()
        assertReadyTimezone(confirmed)
        assertTimezoneRequests("Asia/Tokyo")

        api.resetWrite()
        pickTimezone("Asia/Shanghai")
        assertEquals("Asia/Shanghai", api.stored.timezone)
        assertNull(state.pending)
    }

    @Test
    fun rejectionOfAnOlderTimezonePreservesNewerChoicesAndSendsThem() = check {
        val release = api.holdWrite({ it.timezone == "Asia/Tokyo" }) { throw badRequestError() }
        pickTimezone("Asia/Tokyo")
        model.selectTimezone("Asia/Shanghai")
        model.selectTheme(Theme.DARK)
        complete(release)
        val expected =
            listOf(
                patch(timezone = "Asia/Tokyo"),
                patch(timezone = "Asia/Shanghai", theme = Theme.DARK),
            )
        assertEquals(expected, api.requests)
        assertEquals("Asia/Shanghai", api.stored.timezone)
        assertEquals(Theme.DARK, api.stored.theme)
        assertNull(state.pending)
    }

    @Test
    fun rejectedTimezonePreservesThePreviousScheduleRepair() = check {
        triggerTimezoneConflict("Asia/Tokyo")
        assertEquals("Asia/Tokyo", state.confirmed.timezone)
        assertStatus(PreferenceStatus.SaveFailed)

        api.write = { update ->
            if (update.timezone == "Asia/Shanghai") throw badRequestError() else api.persist(update)
        }
        pickTimezone("Asia/Shanghai")
        assertTrue(state.timezoneScheduleUpdatePending)
        assertEquals(2, api.requests.size)

        pickTimezone(state.timezone)
        assertTimezoneRequests("Asia/Tokyo", "Asia/Shanghai", "Asia/Tokyo")
        assertEquals("Asia/Tokyo", state.timezone)
        assertNull(state.pending)
    }

    @Test
    fun ambiguousAppearanceSaveKeepsTheLocalValueAndOnlySavesTheNextEdit() = check {
        api.write = { throw ApiFailure.IncompatibleResponse() }
        runStep { model.selectColorTheme(ColorTheme.BERRY_BLUSH) }
        assertStatus(PreferenceStatus.Ready)
        assertEquals(ColorTheme.BERRY_BLUSH, state.localSnapshot.colorTheme)
        assertEquals(ColorTheme.DEFAULT, state.confirmed.colorTheme)
        assertNull(state.pending)
        assertNotice(keptAppearance = true, rolledBack = false)
        assertEquals(0, api.reads)

        api.resetWrite()
        pickLocale(MemberLocale.JA_JP)
        val expected =
            listOf(patch(colorTheme = ColorTheme.BERRY_BLUSH), patch(locale = MemberLocale.JA_JP))
        assertEquals(expected, api.requests)
        assertEquals(ColorTheme.BERRY_BLUSH, state.localSnapshot.colorTheme)
        assertEquals(MemberLocale.JA_JP, state.confirmed.locale)
        assertEquals(0, api.reads)
        assertEquals(1, model.notices.value.size)
    }

    @Test
    fun newerTimezoneSavesAfterAnEarlierScheduleConflict() = check {
        val gate = holdTimezoneConflict("Asia/Tokyo")
        model.selectTimezone("Asia/Seoul")
        model.selectTimezone("Asia/Shanghai")
        complete(gate)
        assertTimezoneRequests("Asia/Tokyo", "Asia/Shanghai")
        assertEquals("Asia/Shanghai", api.stored.timezone)
        assertEquals("Asia/Shanghai", state.confirmed.timezone)
        assertNull(state.pending)
    }

    @Test
    fun appearanceEditCanProceedAfterAnOlderScheduleRepairIsThrottled() = check {
        triggerTimezoneConflict("Asia/Tokyo")
        val throttle =
            api.holdWrite({ it.timezone != null }) {
                throw httpError(429, retryAfter = 10)
            }
        pickTimezone(state.timezone)
        model.selectTheme(Theme.DARK)
        complete(throttle)
        assertEquals(3, api.requests.size)
        assertEquals(patch(theme = Theme.DARK), api.requests.last())
        assertEquals(Theme.DARK, state.confirmed.theme)
        assertTrue(state.timezoneScheduleUpdatePending)
        advance(10_000)
        assertEquals(3, api.requests.size)
    }

    @Test
    fun timezoneConflictRetryRespectsANewerSavedTimezone() = check {
        triggerTimezoneConflict("Asia/Tokyo")
        assertStatus(PreferenceStatus.SaveFailed)
        api.updateStored { copy(timezone = "Asia/Shanghai") }
        api.resetWrite()
        pickTimezone(state.timezone)
        assertEquals(listOf(patch(timezone = "Asia/Tokyo")), api.requests)
        assertReadyTimezone("Asia/Shanghai")
    }

    @Test
    fun lostTimezoneWriteResponseRollsBackAndNormalRefreshAdoptsTheServerValue() = check {
        val original = state.timezone
        api.loseWriteResponse()
        pickTimezone("Asia/Tokyo")
        assertReadyTimezone(original)
        assertFalse(state.timezoneScheduleUpdatePending)
        assertNotice(timezoneOnly = true)
        assertEquals(0, api.reads)
        refresh()
        assertEquals("Asia/Tokyo", state.timezone)
        assertEquals(1, api.reads)
        assertEquals(listOf(patch(timezone = "Asia/Tokyo")), api.requests)
    }

    @Test
    fun choicesQueuedDuringAReadOnlySendTheLastValue() = check {
        val read = api.holdLoad()
        refresh()
        model.selectTheme(Theme.DARK)
        model.selectTheme(Theme.LIGHT)
        model.selectTimezone("Asia/Tokyo")
        pickTimezone("Asia/Shanghai")
        assertEquals(Theme.LIGHT, state.theme)
        assertEquals("Asia/Shanghai", state.timezone)
        assertEquals("UTC", state.confirmed.timezone)
        assertTrue(api.requests.isEmpty())

        complete(read)
        assertEquals(Theme.LIGHT, state.confirmed.theme)
        assertEquals(Theme.LIGHT, api.requests.single().theme)
        assertEquals("Asia/Shanghai", api.requests.single().timezone)
        assertEquals("Asia/Shanghai", state.confirmed.timezone)
    }

    @Test
    fun throttledLocaleSaveHonorsRetryAfterThenRollsBack() = check {
        val confirmed = state.locale
        api.write = { throw httpError(429, retryAfter = 2L) }
        model.selectLocale(MemberLocale.JA_JP)
        advance(3_999)
        assertEquals(MemberLocale.JA_JP, state.locale)
        assertWriteTimes(0L, 2_000L)

        advance(1)
        assertWriteTimes(0L, 2_000L, 4_000L)
        assertEquals(confirmed, state.locale)
        assertNull(state.pending)
        assertNotice(rolledBack = true)
        assertEquals(0, api.reads)
    }

    @Test
    fun anIndependentEditKeepsTheServerDelayForAStillPendingThrottledField() = check {
        api.write = { update ->
            if (api.writeTimes.size == 1) throw httpError(429, retryAfter = 10)
            api.persist(update)
        }
        pickLocale(MemberLocale.JA_JP)
        model.selectTheme(Theme.DARK)
        advance(9_999)
        assertWriteTimes(0L)
        assertEquals(Theme.DARK, state.theme)

        advance(1)
        assertWriteTimes(0L, 10_000L)
        assertEquals(patch(locale = MemberLocale.JA_JP, theme = Theme.DARK), api.requests.last())
        assertNull(state.pending)
    }

    @Test
    fun anIndependentEditDuringARetryDoesNotResetTheCurrentSaveBudget() = check {
        val secondWrite = CompletableDeferred<Unit>()
        api.write = {
            if (api.writeTimes.size == 2) secondWrite.await()
            throw httpError(429, retryAfter = 2L)
        }
        val confirmed = state.locale
        model.selectLocale(MemberLocale.JA_JP)
        advance(2_000)
        model.selectTheme(Theme.DARK)
        complete(secondWrite)

        advance(4_000)
        assertWriteTimes(0L, 2_000L, 4_000L)
        assertEquals(confirmed, state.locale)
        assertEquals(Theme.DARK, state.localSnapshot.theme)
        assertNull(state.pending)
    }

    @Test
    fun retiredOwnerRejectsNonCooperativeLateReadAndOldUiActions() = check {
        val gate = api.holdFirstNonCancellableLoad { api.stored.copy(locale = MemberLocale.JA_JP) }
        refresh()
        store.clear()
        complete(gate)
        assertEquals(MemberLocale.EN_US, state.confirmed.locale)
        model.selectColorTheme(ColorTheme.GOLDEN_HOUR)
        model.selectTheme(Theme.DARK)
        pickTimezone(state.timezone)
        assertTrue(api.requests.isEmpty())
    }
}

class MemberPreferencesRefreshTest {
    @Test
    fun incompatiblePreferencesStopTheRetryWithoutEvictingConfirmedContent() = check {
        val confirmed = state.confirmed
        api.load = { throw ApiFailure.IncompatibleResponse() }
        refresh()
        assertStatus(PreferenceStatus.RefreshFailed)
        assertEquals(confirmed, state.confirmed)
        advance(6_000L)
        assertEquals(1, api.reads)
    }

    @Test
    fun lateReadCannotPublishAndDueRefreshWaitsForThePendingWrite() = check {
        val readGate = api.holdFirstNonCancellableLoad {
            api.stored.copy(locale = MemberLocale.JA_JP)
        }
        val writeGate = api.holdWrite()
        model.foreground(true)
        advance(600_000)
        assertEquals(1, api.reads)

        model.showSettings(true)
        model.selectLocale(MemberLocale.ZH_HANT)
        closeSettings()
        assertEquals(MemberLocale.ZH_HANT, state.locale)
        assertTrue(api.requests.isEmpty())
        complete(readGate)
        assertEquals(MemberLocale.EN_US, state.confirmed.locale)
        assertEachCount(1, api.requests.size, api.reads)
        complete(writeGate)
        assertEquals(2, api.reads)
        assertEquals(MemberLocale.ZH_HANT, state.confirmed.locale)
    }

    @Test
    fun settingsEntryCancelsTheRetryWaitAndRetirementStopsTheNextRead() = check {
        api.load = { throw httpError(503, retryAfter = 1) }
        model.foreground(true)
        advance(600_000)
        assertEquals(1, api.reads)
        model.showSettings(true)
        advance(1_000)
        assertEquals(1, api.reads)
        assertStatus(PreferenceStatus.Ready)

        api.load = { api.stored }
        closeSettings()
        assertEquals(2, api.reads)
        store.clear()
        advance(600_000)
        assertEquals(2, api.reads)
    }

    @Test
    fun foregroundRefreshAppliesAnAmbiguousLanguageWriteAfterSettingsCloses() = check {
        api.loseWriteResponse()
        openForegroundSettings()
        pickLocale(MemberLocale.JA_JP)
        assertStatus(PreferenceStatus.Ready)
        assertEquals(MemberLocale.EN_US, state.locale)
        assertNotice(rolledBack = true)
        assertNull(model.pendingForWorkspaceRestore())
        assertEquals(0, api.reads)

        model.showSettings(false)
        advance(599_999)
        assertEquals(0, api.reads)
        advance(1)
        assertEachCount(1, api.reads, api.requests.size)
        assertEquals(MemberLocale.JA_JP, state.confirmed.locale)
        assertNull(state.pending)
    }
}

private fun check(
    setup: PreferencesService.() -> Unit = {},
    block: suspend PreferencesEnv.() -> Unit,
) = runTest {
    val service = PreferencesService { testScheduler.currentTime }.apply(setup)
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val store = ViewModelStore()
    try {
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        MemberPreferencesModel(service.stored, service, { true }, {}) {
                            testScheduler.currentTime
                        }
                    }
                },
            )[MemberPreferencesModel::class.java]
        PreferencesEnv(this, model, service, store).block()
    } finally {
        try {
            store.clear()
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
