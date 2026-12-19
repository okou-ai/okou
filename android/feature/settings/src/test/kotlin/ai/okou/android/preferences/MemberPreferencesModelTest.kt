@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.preferences

import ai.okou.android.api.ApiFailure
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

private fun testPreferences(): MemberPreferences =
    MemberPreferences(
        timezone = "UTC",
        locale = MemberLocale.EN_US,
        supportedLocales = MemberLocale.entries,
        theme = MemberTheme.SYSTEM,
        colorTheme = MemberColorTheme.DEFAULT,
    )

private val MemberPreferencesModel.state
    get() = uiState.value

private fun httpError(code: Int, errorCode: String? = null, retryAfterSeconds: Long? = null) =
    ApiFailure.Http(code, errorCode, null, retryAfterSeconds)

private fun conflictError() = httpError(409, "CONFLICT")

private fun badRequestError() = httpError(400, "BAD_REQUEST")

private fun offlineError() = ApiFailure.Network(ConnectException("offline"))

private fun TestScope.advance(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
}

private fun TestScope.refreshAndRun(model: MemberPreferencesModel) {
    model.refresh()
    runCurrent()
}

private fun TestScope.pickTimezone(
    model: MemberPreferencesModel,
    timezone: String,
    missingOnServer: Boolean = false,
) {
    model.selectTimezone(timezone, missingOnServer)
    runCurrent()
}

private fun TestScope.pickLocale(model: MemberPreferencesModel, locale: MemberLocale) {
    model.selectLocale(locale)
    runCurrent()
}

private fun TestScope.completeGate(gate: CompletableDeferred<Unit>) {
    gate.complete(Unit)
    runCurrent()
}

private fun TestScope.closeSettings(model: MemberPreferencesModel) {
    model.showSettings(false)
    runCurrent()
}

private fun openForegroundSettings(model: MemberPreferencesModel) {
    model.foreground(true)
    model.showSettings(true)
}

private fun assertReadyTimezone(model: MemberPreferencesModel, timezone: String) {
    assertEquals(PreferenceStatus.Ready, model.state.status)
    assertEquals(timezone, model.state.timezone)
    assertNull(model.state.pending)
}

private fun patch(
    timezone: String? = null,
    theme: MemberTheme? = null,
    colorTheme: MemberColorTheme? = null,
    locale: MemberLocale? = null,
) =
    MemberPreferencesUpdate(
        timezone = timezone,
        theme = theme,
        colorTheme = colorTheme,
        locale = locale,
    )

private fun MemberPreferencesModelTest.Service.countReads(): () -> Int {
    var reads = 0
    load = { stored.also { reads++ } }
    return { reads }
}

private fun MemberPreferencesModelTest.Service.holdLoad(): CompletableDeferred<Unit> =
    CompletableDeferred<Unit>().also { gate ->
        load = {
            gate.await()
            stored
        }
    }

private fun MemberPreferencesModelTest.Service.holdWrite(): CompletableDeferred<Unit> =
    CompletableDeferred<Unit>().also { gate ->
        val persist = write
        write = { update ->
            gate.await()
            persist(update)
        }
    }

private fun MemberPreferencesModelTest.Service.holdFirstNonCancellableLoad(
    onFirst: () -> MemberPreferences,
): Pair<CompletableDeferred<Unit>, () -> Int> {
    val gate = CompletableDeferred<Unit>()
    var reads = 0
    load = {
        if (++reads == 1) {
            withContext(NonCancellable) { gate.await() }
            onFirst()
        } else stored
    }
    return gate to { reads }
}

private fun MemberPreferencesModelTest.Service.failWithConflict(
    predicate: (MemberPreferencesUpdate) -> Boolean = { true },
    before: suspend () -> Unit = {},
): suspend (MemberPreferencesUpdate) -> MemberPreferences {
    val save = write
    write = { request ->
        if (predicate(request)) {
            before()
            val _ = save(request)
            throw conflictError()
        } else {
            save(request)
        }
    }
    return save
}

private fun TestScope.triggerTimezoneConflict(
    model: MemberPreferencesModel,
    service: MemberPreferencesModelTest.Service,
    timezone: String,
): suspend (MemberPreferencesUpdate) -> MemberPreferences {
    val save = service.failWithConflict()
    pickTimezone(model, timezone)
    return save
}

private fun TestScope.holdTimezoneConflict(
    model: MemberPreferencesModel,
    service: MemberPreferencesModelTest.Service,
    timezone: String,
): CompletableDeferred<Unit> =
    CompletableDeferred<Unit>().also { gate ->
        service.failWithConflict(predicate = { it.timezone == timezone }) { gate.await() }
        pickTimezone(model, timezone)
    }

class MemberPreferencesModelTest {
    internal class Service : MemberPreferencesService {
        var stored = testPreferences()
        val requests = mutableListOf<MemberPreferencesUpdate>()
        var load: suspend () -> MemberPreferences = { stored }
        var write: suspend (MemberPreferencesUpdate) -> MemberPreferences = { request ->
            stored =
                stored.copy(
                    theme = request.theme ?: stored.theme,
                    colorTheme = request.colorTheme ?: stored.colorTheme,
                    locale = request.locale ?: stored.locale,
                    timezone = request.timezone ?: stored.timezone,
                )
            stored
        }

        override suspend fun preferences() = load()

        override suspend fun updatePreferences(update: MemberPreferencesUpdate): MemberPreferences {
            requests += update
            return write(update)
        }
    }

    @Test
    fun preferenceRefreshKeepsConfirmedDataThroughTwoRetries() = check { model, service, _ ->
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val confirmed = model.state.confirmed
        val attempts = mutableListOf<Long>()
        service.load = {
            attempts += currentTime
            throw httpError(503, retryAfterSeconds = if (attempts.size == 1) 0L else null)
        }
        val started = currentTime
        refreshAndRun(model)
        assertEquals(listOf(started, started), attempts)
        advanceTimeBy(3_000)
        assertEquals(listOf(started, started), attempts)
        assertEquals(PreferenceStatus.Refreshing, model.state.status)
        assertEquals(confirmed, model.state.confirmed)

        runCurrent()
        assertEquals(listOf(started, started, started + 3_000), attempts)
        assertEquals(PreferenceStatus.RefreshFailed, model.state.status)
        assertEquals(confirmed, model.state.confirmed)
        advanceTimeBy(60_000)
        assertEquals(3, attempts.size)

        service.load = { confirmed.copy(locale = MemberLocale.JA_JP) }
        refreshAndRun(model)
        assertEquals(MemberLocale.JA_JP, model.state.confirmed.locale)
    }

    @Test
    fun absentPaletteAndUnavailableSavedLocaleHaveDisplayDefaultsWithoutAWrite() =
        check({
            stored =
                stored.copy(
                    colorTheme = null,
                    locale = MemberLocale.JA_JP,
                    supportedLocales = listOf(MemberLocale.EN_US),
                )
        }) { model, api, _ ->
            runCurrent()
            assertEquals(MemberColorTheme.DEFAULT, model.state.colorTheme)
            assertEquals(MemberLocale.EN_US, model.state.locale)
            assertNull(model.state.confirmed.colorTheme)
            pickLocale(model, MemberLocale.ZH_HANT)
            assertTrue(api.requests.isEmpty())
            assertEquals(MemberLocale.JA_JP, api.stored.locale)
        }

    @Test
    fun missingServerTimezoneCanConfirmTheExistingLocalZone() = check { model, api, _ ->
        val timezone = model.state.timezone
        pickTimezone(model, timezone)
        assertTrue(api.requests.isEmpty())

        pickTimezone(model, timezone, missingOnServer = true)
        assertEquals(listOf(timezone), api.requests.map { it.timezone })
        assertEquals(timezone, model.state.confirmed.timezone)
        assertEquals(1L, model.state.timezoneConfirmation)
    }

    @Test
    fun rejectedTimezoneRestoresTheConfirmedValueAndAllowsAnotherSelection() =
        check { model, api, _ ->
            val confirmed = model.state.timezone
            val save = api.write
            api.write = { throw badRequestError() }
            model.selectTimezone("Asia/Tokyo")
            assertEquals("Asia/Tokyo", model.state.timezone)
            runCurrent()

            assertReadyTimezone(model, confirmed)
            assertEquals(listOf("Asia/Tokyo"), api.requests.map { it.timezone })

            api.write = save
            pickTimezone(model, "Asia/Shanghai")
            assertEquals("Asia/Shanghai", api.stored.timezone)
            assertNull(model.state.pending)
        }

    @Test
    fun rejectionOfAnOlderTimezonePreservesNewerChoicesAndSendsThem() = check { model, api, _ ->
        val release = CompletableDeferred<Unit>()
        val save = api.write
        api.write = { update ->
            if (update.timezone == "Asia/Tokyo") {
                release.await()
                throw badRequestError()
            }
            save(update)
        }
        pickTimezone(model, "Asia/Tokyo")
        model.selectTimezone("Asia/Shanghai")
        model.selectTheme(MemberTheme.DARK)
        completeGate(release)

        assertEquals(
            listOf(
                patch(timezone = "Asia/Tokyo"),
                patch(timezone = "Asia/Shanghai", theme = MemberTheme.DARK),
            ),
            api.requests,
        )
        assertEquals("Asia/Shanghai", api.stored.timezone)
        assertEquals(MemberTheme.DARK, api.stored.theme)
        assertNull(model.state.pending)
    }

    @Test
    fun rejectedTimezonePreservesThePreviousScheduleRepair() = check { model, api, _ ->
        val save = triggerTimezoneConflict(model, api, "Asia/Tokyo")
        assertEquals("Asia/Tokyo", model.state.confirmed.timezone)
        assertEquals(PreferenceStatus.SaveFailed, model.state.status)

        api.write = { update ->
            if (update.timezone == "Asia/Shanghai") throw badRequestError()
            save(update)
        }
        pickTimezone(model, "Asia/Shanghai")

        assertTrue(model.state.timezoneScheduleUpdatePending)
        assertEquals(2, api.requests.size)
        pickTimezone(model, model.state.timezone)

        assertEquals(
            listOf("Asia/Tokyo", "Asia/Shanghai", "Asia/Tokyo"),
            api.requests.map { it.timezone },
        )
        assertEquals("Asia/Tokyo", model.state.timezone)
        assertNull(model.state.pending)
    }

    @Test
    fun heldSaveKeepsTheLatestChoicesAndSerializesTheNextPatch() = check { model, api, _ ->
        val gate = api.holdWrite()
        pickLocale(model, MemberLocale.ZH_HANT)
        assertEquals(PreferenceStatus.Saving, model.state.status)
        assertEquals(MemberLocale.ZH_HANT, model.state.locale)
        assertEquals(MemberLocale.EN_US, model.state.confirmed.locale)
        model.refresh()
        model.selectColorTheme(MemberColorTheme.BERRY_BLUSH)
        model.selectLocale(MemberLocale.JA_JP)
        model.selectLocale(MemberLocale.ZH_HANS)
        assertEquals(PreferenceStatus.Saving, model.state.status)
        assertEquals(MemberLocale.ZH_HANS, model.state.locale)
        assertEquals(1, api.requests.size)
        completeGate(gate)
        assertEquals(PreferenceStatus.Ready, model.state.status)
        assertEquals(MemberLocale.ZH_HANS, model.state.confirmed.locale)
        assertEquals(MemberColorTheme.BERRY_BLUSH, model.state.confirmed.colorTheme)
        assertEquals(2, api.requests.size)
        assertNull(api.requests.first().colorTheme)
        assertNull(api.requests.last().theme)
        assertNull(api.requests.last().timezone)
    }

    @Test
    fun ambiguousAppearanceSaveKeepsTheLocalValueAndOnlySavesTheNextEdit() =
        check { model, api, _ ->
            val commit = api.write
            val reads = api.countReads()
            api.write = { throw ApiFailure.IncompatibleResponse() }
            model.selectColorTheme(MemberColorTheme.BERRY_BLUSH)
            runCurrent()

            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(
                MemberColorTheme.BERRY_BLUSH,
                model.state.localSnapshot.colorTheme,
            )
            assertEquals(MemberColorTheme.DEFAULT, model.state.confirmed.colorTheme)
            assertNull(model.state.pending)
            assertTrue(model.notices.value.single().keptAppearance)
            assertFalse(model.notices.value.single().rolledBack)
            assertEquals(0, reads())

            api.write = commit
            pickLocale(model, MemberLocale.JA_JP)
            assertEquals(
                listOf(
                    patch(colorTheme = MemberColorTheme.BERRY_BLUSH),
                    patch(locale = MemberLocale.JA_JP),
                ),
                api.requests,
            )
            assertEquals(
                MemberColorTheme.BERRY_BLUSH,
                model.state.localSnapshot.colorTheme,
            )
            assertEquals(MemberLocale.JA_JP, model.state.confirmed.locale)
            assertEquals(0, reads())
            assertEquals(1, model.notices.value.size)
        }

    @Test
    fun timezoneConflictAcknowledgesEverySavedFieldAndRetriesOnlyTheSchedule() =
        check { model, api, _ ->
            val save = api.failWithConflict()
            val read = api.holdLoad()
            refreshAndRun(model)
            model.selectTheme(MemberTheme.DARK)
            model.selectTimezone("Asia/Tokyo")
            completeGate(read)
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            assertEquals("Asia/Tokyo", api.stored.timezone)
            assertEquals(MemberTheme.DARK, api.stored.theme)

            api.stored = api.stored.copy(theme = MemberTheme.LIGHT)
            api.write = save
            pickTimezone(model, model.state.timezone)

            assertEquals(
                listOf(
                    patch(timezone = "Asia/Tokyo", theme = MemberTheme.DARK),
                    patch(timezone = "Asia/Tokyo"),
                ),
                api.requests,
            )
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(MemberTheme.DARK, model.state.confirmed.theme)
            assertEquals(MemberTheme.LIGHT, api.stored.theme)
            assertNull(model.state.pending)

            refreshAndRun(model)
            assertEquals(MemberTheme.LIGHT, model.state.confirmed.theme)
        }

    @Test
    fun newerTimezoneSavesAfterAnEarlierScheduleConflict() = check { model, api, _ ->
        val gate = holdTimezoneConflict(model, api, "Asia/Tokyo")
        model.selectTimezone("Asia/Seoul")
        model.selectTimezone("Asia/Shanghai")
        completeGate(gate)

        assertEquals(listOf("Asia/Tokyo", "Asia/Shanghai"), api.requests.map { it.timezone })
        assertEquals("Asia/Shanghai", api.stored.timezone)
        assertEquals("Asia/Shanghai", model.state.confirmed.timezone)
        assertNull(model.state.pending)
    }

    @Test
    fun queuedAppearanceSavesIndependentlyOfTheAcknowledgedScheduleRepair() =
        check { model, api, _ ->
            val reads = api.countReads()
            val gate = holdTimezoneConflict(model, api, "Asia/Tokyo")
            model.selectTheme(MemberTheme.DARK)
            completeGate(gate)

            assertEquals(
                listOf(
                    patch(timezone = "Asia/Tokyo"),
                    patch(theme = MemberTheme.DARK),
                ),
                api.requests,
            )
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals("Asia/Tokyo", model.state.confirmed.timezone)
            assertEquals(MemberTheme.DARK, api.stored.theme)
            assertEquals(0, reads())

            api.stored = api.stored.copy(timezone = "Asia/Shanghai")
            refreshAndRun(model)
            assertEquals(1, reads())
            assertEquals("Asia/Shanghai", model.state.timezone)
            assertNull(model.state.pending)
        }

    @Test
    fun appearanceEditCanProceedAfterAnOlderScheduleRepairIsThrottled() = check { model, api, _ ->
        val save = triggerTimezoneConflict(model, api, "Asia/Tokyo")
        val throttle = CompletableDeferred<Unit>()
        api.write = { update ->
            if (update.timezone != null) {
                throttle.await()
                throw httpError(429, retryAfterSeconds = 10)
            }
            save(update)
        }
        pickTimezone(model, model.state.timezone)
        model.selectTheme(MemberTheme.DARK)
        completeGate(throttle)

        assertEquals(3, api.requests.size)
        assertEquals(patch(theme = MemberTheme.DARK), api.requests.last())
        assertEquals(MemberTheme.DARK, model.state.confirmed.theme)
        assertTrue(model.state.timezoneScheduleUpdatePending)
        advance(10_000)
        assertEquals(3, api.requests.size)
    }

    @Test
    fun timezoneConflictRetryRespectsANewerSavedTimezone() = check { model, api, _ ->
        val save = triggerTimezoneConflict(model, api, "Asia/Tokyo")
        assertEquals(PreferenceStatus.SaveFailed, model.state.status)

        api.stored = api.stored.copy(timezone = "Asia/Shanghai")
        api.write = save
        pickTimezone(model, model.state.timezone)

        assertEquals(listOf(patch(timezone = "Asia/Tokyo")), api.requests)
        assertReadyTimezone(model, "Asia/Shanghai")
    }

    @Test
    fun lostTimezoneWriteResponseRollsBackAndNormalRefreshAdoptsTheServerValue() =
        check { model, api, _ ->
            val original = model.state.timezone
            val commit = api.write
            val reads = api.countReads()
            api.write = { request ->
                val _ = commit(request)
                throw IOException("response lost")
            }
            pickTimezone(model, "Asia/Tokyo")
            assertReadyTimezone(model, original)
            assertFalse(model.state.timezoneScheduleUpdatePending)
            assertTrue(model.notices.value.single().timezoneOnly)
            assertEquals(0, reads())
            refreshAndRun(model)

            assertEquals("Asia/Tokyo", model.state.timezone)
            assertEquals(1, reads())
            assertEquals(listOf(patch(timezone = "Asia/Tokyo")), api.requests)
        }

    @Test
    fun choicesQueuedDuringAReadOnlySendTheLastValue() = check { model, api, _ ->
        val read = api.holdLoad()
        refreshAndRun(model)
        model.selectTheme(MemberTheme.DARK)
        model.selectTheme(MemberTheme.LIGHT)
        model.selectTimezone("Asia/Tokyo")
        pickTimezone(model, "Asia/Shanghai")
        assertEquals(MemberTheme.LIGHT, model.state.theme)
        assertEquals("Asia/Shanghai", model.state.timezone)
        assertEquals("UTC", model.state.confirmed.timezone)
        assertTrue(api.requests.isEmpty())

        completeGate(read)
        assertEquals(MemberTheme.LIGHT, model.state.confirmed.theme)
        assertEquals(MemberTheme.LIGHT, api.requests.single().theme)
        assertEquals("Asia/Shanghai", api.requests.single().timezone)
        assertEquals("Asia/Shanghai", model.state.confirmed.timezone)
    }

    @Test
    fun throttledLocaleSaveHonorsRetryAfterThenRollsBack() = check { model, api, _ ->
        val confirmed = model.state.locale
        val writes = mutableListOf<Long>()
        val reads = api.countReads()
        api.write = {
            writes += currentTime
            throw httpError(429, retryAfterSeconds = 2L)
        }
        model.selectLocale(MemberLocale.JA_JP)
        advance(3_999)
        assertEquals(MemberLocale.JA_JP, model.state.locale)
        assertEquals(listOf(0L, 2_000L), writes)

        advance(1)
        assertEquals(listOf(0L, 2_000L, 4_000L), writes)
        assertEquals(confirmed, model.state.locale)
        assertNull(model.state.pending)
        assertTrue(model.notices.value.single().rolledBack)
        assertEquals(0, reads())
    }

    @Test
    fun anIndependentEditKeepsTheServerDelayForAStillPendingThrottledField() =
        check { model, api, _ ->
            val save = api.write
            val writes = mutableListOf<Long>()
            api.write = { update ->
                writes += currentTime
                if (writes.size == 1) throw httpError(429, retryAfterSeconds = 10)
                save(update)
            }
            pickLocale(model, MemberLocale.JA_JP)
            model.selectTheme(MemberTheme.DARK)
            advance(9_999)
            assertEquals(listOf(0L), writes)
            assertEquals(MemberTheme.DARK, model.state.theme)

            advance(1)
            assertEquals(listOf(0L, 10_000L), writes)
            assertEquals(
                patch(
                    locale = MemberLocale.JA_JP,
                    theme = MemberTheme.DARK,
                ),
                api.requests.last(),
            )
            assertNull(model.state.pending)
        }

    @Test
    fun anIndependentEditDuringARetryDoesNotResetTheCurrentSaveBudget() = check { model, api, _ ->
        val secondWrite = CompletableDeferred<Unit>()
        val writes = mutableListOf<Long>()
        api.write = {
            writes += currentTime
            if (writes.size == 2) secondWrite.await()
            throw httpError(429, retryAfterSeconds = 2L)
        }
        val confirmed = model.state.locale
        model.selectLocale(MemberLocale.JA_JP)
        advance(2_000)
        model.selectTheme(MemberTheme.DARK)
        completeGate(secondWrite)

        advance(4_000)
        assertEquals(listOf(0L, 2_000L, 4_000L), writes)
        assertEquals(confirmed, model.state.locale)
        assertEquals(MemberTheme.DARK, model.state.localSnapshot.theme)
        assertNull(model.state.pending)
    }

    @Test
    fun sharedAppearanceReadsCanonicalModeAndKeepsLocalModeOnRejection() =
        check({ stored = stored.copy(theme = null) }) { model, api, _ ->
            assertEquals(MemberTheme.SYSTEM, model.state.theme)
            assertTrue(api.requests.isEmpty())

            api.stored = api.stored.copy(theme = MemberTheme.DARK)
            refreshAndRun(model)
            assertEquals(MemberTheme.DARK, model.state.confirmed.theme)

            val save = api.write
            api.write = { throw badRequestError() }
            model.selectTheme(MemberTheme.LIGHT)
            runCurrent()
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(MemberTheme.LIGHT, model.state.localSnapshot.theme)
            assertEquals(MemberTheme.DARK, model.state.confirmed.theme)
            assertNull(model.state.pending)
            val notice = model.notices.value.single()
            assertFalse(notice.rolledBack)
            assertTrue(notice.keptAppearance)
            assertEquals(patch(theme = MemberTheme.LIGHT), api.requests.single())

            api.write = save
            pickLocale(model, MemberLocale.JA_JP)
            assertNull(api.requests.last().theme)
            assertEquals(MemberTheme.LIGHT, model.state.theme)
            refreshAndRun(model)
            assertEquals(MemberTheme.DARK, model.state.theme)
        }

    @Test
    fun retiredOwnerRejectsNonCooperativeLateReadAndOldUiActions() = check { model, api, store ->
        val gate = CompletableDeferred<Unit>()
        api.load = {
            withContext(NonCancellable) { gate.await() }
            api.stored.copy(locale = MemberLocale.JA_JP)
        }
        refreshAndRun(model)
        store.clear()
        completeGate(gate)
        assertEquals(MemberLocale.EN_US, model.state.confirmed.locale)
        model.selectColorTheme(MemberColorTheme.GOLDEN_HOUR)
        model.selectTheme(MemberTheme.DARK)
        pickTimezone(model, model.state.timezone)
        assertTrue(api.requests.isEmpty())
    }
}

class MemberPreferencesRefreshTest {
    @Test
    fun incompatiblePreferencesStopTheRetryWithoutEvictingConfirmedContent() =
        check { model, service, _ ->
            val confirmed = model.state.confirmed
            var reads = 0
            service.load = {
                reads++
                throw ApiFailure.IncompatibleResponse()
            }
            refreshAndRun(model)
            assertEquals(PreferenceStatus.RefreshFailed, model.state.status)
            assertEquals(confirmed, model.state.confirmed)
            advance(6_000L)
            assertEquals(1, reads)
        }

    @Test
    fun ambiguousScheduleRepairKeepsTheAcknowledgedTimezoneAndRequiresAnotherExplicitRetry() =
        check { model, service, _ ->
            val commit = triggerTimezoneConflict(model, service, "Asia/Tokyo")
            assertTrue(model.state.timezoneScheduleUpdatePending)

            service.write = { throw IOException("repair response lost") }
            pickTimezone(model, model.state.timezone)
            assertEquals(2, service.requests.size)

            service.stored = service.stored.copy(timezone = "Asia/Shanghai")
            service.write = commit
            advance(10_000)
            assertEquals("Asia/Tokyo", model.state.timezone)
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals(2, service.requests.size)

            pickTimezone(model, model.state.timezone)
            assertEquals(2, service.requests.size)
            assertEquals("Asia/Shanghai", service.stored.timezone)
            assertEquals("Asia/Shanghai", model.state.timezone)
            assertNull(model.state.pending)
        }

    @Test
    fun aNewerLanguageChoiceFollowsTheAmbiguousAttemptWithoutAnotherRead() =
        check { model, service, _ ->
            val firstWrite = CompletableDeferred<Unit>()
            val commit = service.write
            val reads = service.countReads()
            service.write = { request ->
                if (request.locale == MemberLocale.JA_JP) {
                    firstWrite.await()
                    val _ = commit(request)
                    throw IOException("response lost")
                }
                commit(request)
            }

            pickLocale(model, MemberLocale.JA_JP)
            assertNull(model.pendingForWorkspaceRestore())
            model.selectLocale(MemberLocale.EN_US)
            assertEquals(MemberLocale.EN_US, model.pendingForWorkspaceRestore()?.locale)
            assertEquals(MemberLocale.EN_US, model.state.locale)
            completeGate(firstWrite)
            assertEquals(0, reads())

            assertEquals(
                listOf(MemberLocale.JA_JP, MemberLocale.EN_US),
                service.requests.map { it.locale },
            )
            assertEquals(MemberLocale.EN_US, service.stored.locale)
            assertEquals(MemberLocale.EN_US, model.state.confirmed.locale)
            assertNull(model.state.pending)
        }

    @Test
    fun overdueRefreshRunsOnResumeAndWaitsUntilTheSettingsVisitEnds() = check { model, service, _ ->
        val attempts = mutableListOf<Long>()
        service.load = {
            attempts += currentTime
            service.stored
        }
        model.foreground(true)
        advance(599_999)
        assertTrue(attempts.isEmpty())

        model.foreground(false)
        advanceTimeBy(10_001)
        assertTrue(attempts.isEmpty())
        model.foreground(true)
        runCurrent()
        assertEquals(listOf(610_000L), attempts)

        model.showSettings(true)
        advanceTimeBy(600_000)
        model.showSettings(true)
        model.foreground(false)
        model.foreground(true)
        runCurrent()
        assertEquals(listOf(610_000L), attempts)
        closeSettings(model)
        assertEquals(listOf(610_000L, 1_210_000L), attempts)

        advance(600_000)
        assertEquals(listOf(610_000L, 1_210_000L, 1_810_000L), attempts)
    }

    @Test
    fun lateReadCannotPublishAndDueRefreshWaitsForThePendingWrite() = check { model, service, _ ->
        val (readGate, reads) =
            service.holdFirstNonCancellableLoad {
                service.stored.copy(locale = MemberLocale.JA_JP)
            }
        val writeGate = service.holdWrite()
        model.foreground(true)
        advance(600_000)
        assertEquals(1, reads())

        model.showSettings(true)
        model.selectLocale(MemberLocale.ZH_HANT)
        closeSettings(model)
        assertEquals(MemberLocale.ZH_HANT, model.state.locale)
        assertTrue(service.requests.isEmpty())
        completeGate(readGate)
        assertEquals(MemberLocale.EN_US, model.state.confirmed.locale)
        assertEquals(1, service.requests.size)
        assertEquals(1, reads())
        completeGate(writeGate)
        assertEquals(2, reads())
        assertEquals(MemberLocale.ZH_HANT, model.state.confirmed.locale)
    }

    @Test
    fun settingsEntryCancelsTheRetryWaitAndRetirementStopsTheNextRead() =
        check { model, service, store ->
            var reads = 0
            service.load = {
                reads++
                throw httpError(503, retryAfterSeconds = 1)
            }
            model.foreground(true)
            advance(600_000)
            assertEquals(1, reads)
            model.showSettings(true)
            advance(1_000)
            assertEquals(1, reads)
            assertEquals(PreferenceStatus.Ready, model.state.status)

            service.load = { service.stored.also { reads++ } }
            closeSettings(model)
            assertEquals(2, reads)
            store.clear()
            advance(600_000)
            assertEquals(2, reads)
        }

    @Test
    fun automaticRefreshKeepsItsRetryTimingAndBudgetAcrossPauses() = check { model, service, _ ->
        val attempts = mutableListOf<Long>()
        service.load = {
            attempts += currentTime
            when (attempts.size) {
                1 -> throw httpError(429, retryAfterSeconds = 30)
                2,
                3 -> throw offlineError()
                else -> service.stored
            }
        }
        model.foreground(true)
        advance(600_000)
        assertEquals(listOf(600_000L), attempts)

        model.showSettings(true)
        pickLocale(model, MemberLocale.JA_JP)
        assertEquals(MemberLocale.JA_JP, model.state.confirmed.locale)
        advanceTimeBy(1_000)
        closeSettings(model)
        advance(28_999)
        assertEquals(listOf(600_000L), attempts)
        advance(1)
        assertEquals(listOf(600_000L, 630_000L), attempts)

        model.foreground(false)
        advanceTimeBy(1_000)
        model.foreground(true)
        runCurrent()
        advance(1_999)
        assertEquals(listOf(600_000L, 630_000L), attempts)
        advance(1)
        assertEquals(PreferenceStatus.RefreshFailed, model.state.status)

        advance(599_999)
        assertEquals(listOf(600_000L, 630_000L, 633_000L), attempts)
        advance(1)
        assertEquals(listOf(600_000L, 630_000L, 633_000L, 1_233_000L), attempts)
        assertEquals(PreferenceStatus.Ready, model.state.status)
    }

    @Test
    fun foregroundRefreshAppliesAnAmbiguousLanguageWriteAfterSettingsCloses() =
        check { model, service, _ ->
            val save = service.write
            service.write = {
                val _ = save(it)
                throw IOException("response lost")
            }
            val reads = service.countReads()
            openForegroundSettings(model)
            pickLocale(model, MemberLocale.JA_JP)
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(MemberLocale.EN_US, model.state.locale)
            assertTrue(model.notices.value.single().rolledBack)
            assertNull(model.pendingForWorkspaceRestore())
            assertEquals(0, reads())

            model.showSettings(false)
            advance(599_999)
            assertEquals(0, reads())
            advance(1)
            assertEquals(1, reads())
            assertEquals(1, service.requests.size)
            assertEquals(MemberLocale.JA_JP, model.state.confirmed.locale)
            assertNull(model.state.pending)
        }

    @Test
    fun foregroundRefreshContinuesWhileTimezoneScheduleRepairWaitsForRetry() =
        check { model, service, _ ->
            openForegroundSettings(model)
            triggerTimezoneConflict(model, service, "Asia/Tokyo")
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            model.showSettings(false)

            service.load = { throw offlineError() }
            advance(606_000)
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals(1, service.requests.size)

            service.load = { service.stored }
            service.stored = service.stored.copy(locale = MemberLocale.JA_JP)
            advance(600_000)
            assertEquals(MemberLocale.JA_JP, model.state.confirmed.locale)
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            assertEquals(1, service.requests.size)

            service.stored = service.stored.copy(timezone = "Asia/Shanghai")
            advance(600_000)
            assertReadyTimezone(model, "Asia/Shanghai")
            assertEquals(1, service.requests.size)
        }

    @Test
    fun retryingAScheduleLeavesOtherSettingsAndLocalAppearanceInPlace() = check { model, api, _ ->
        val save = api.write
        api.write = { throw IOException("response lost") }
        openForegroundSettings(model)
        model.selectTheme(MemberTheme.DARK)
        runCurrent()

        api.write = save
        triggerTimezoneConflict(model, api, "Asia/Tokyo")

        api.stored = api.stored.copy(locale = MemberLocale.JA_JP)
        val verifyTimezone = api.holdLoad()
        api.write = save
        pickTimezone(model, model.state.timezone)
        model.foreground(false)
        completeGate(verifyTimezone)

        assertEquals(3, api.requests.size)
        assertEquals(patch(timezone = "Asia/Tokyo"), api.requests.last())
        assertEquals(MemberTheme.DARK, model.state.localSnapshot.theme)
        assertEquals(MemberLocale.EN_US, model.state.locale)
        assertFalse(model.state.timezoneScheduleUpdatePending)
    }

    @Test
    fun cancelledRefreshKeepsTimezoneScheduleRepairAvailableToRetry() = check { model, service, _ ->
        openForegroundSettings(model)
        val save = triggerTimezoneConflict(model, service, "Asia/Tokyo")
        model.showSettings(false)

        val (lateRead, reads) =
            service.holdFirstNonCancellableLoad {
                service.stored.copy(timezone = "Asia/Shanghai")
            }
        advance(600_000)
        assertEquals(1, reads())

        model.showSettings(true)
        assertEquals(PreferenceStatus.SaveFailed, model.state.status)
        assertTrue(model.state.timezoneScheduleUpdatePending)
        service.write = save
        model.selectTimezone(model.state.timezone)
        assertEquals(1, service.requests.size)
        completeGate(lateRead)

        assertEquals(2, reads())
        assertEquals(listOf("Asia/Tokyo", "Asia/Tokyo"), service.requests.map { it.timezone })
        assertReadyTimezone(model, "Asia/Tokyo")
    }
}

private fun check(
    setup: MemberPreferencesModelTest.Service.() -> Unit = {},
    block:
        suspend TestScope.(
            MemberPreferencesModel,
            MemberPreferencesModelTest.Service,
            ViewModelStore,
        ) -> Unit,
) = runTest {
    val service = MemberPreferencesModelTest.Service().apply(setup)
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val store = ViewModelStore()
    try {
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        MemberPreferencesModel(
                            service.stored,
                            service,
                            { true },
                            {},
                            monotonicMillis = { testScheduler.currentTime },
                        )
                    }
                },
            )[MemberPreferencesModel::class.java]
        block(model, service, store)
    } finally {
        store.clear()
        runCurrent()
        Dispatchers.resetMain()
    }
}
