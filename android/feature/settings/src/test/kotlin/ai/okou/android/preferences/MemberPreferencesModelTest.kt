package ai.okou.android.preferences

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.UpdatePreferencesRequest
import ai.okou.android.api.generated.UpdatePreferencesRequestColorTheme
import ai.okou.android.api.generated.UpdatePreferencesRequestLocale
import ai.okou.android.api.generated.UpdatePreferencesRequestTheme
import ai.okou.android.api.generated.UserPreferences
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesSupportedLocalesItem
import ai.okou.android.api.generated.UserPreferencesTheme
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

private const val TEST_PREFERENCES =
    """{"timezone":"UTC","locale":"en-US","supportedLocales":["en-US","pt-BR","ja-JP","ko-KR","id-ID","de-DE","es-ES","it-IT","fr-FR","hi-IN","zh-Hans","zh-Hant"],"sendMode":"enter","cloudBrowserEnabledByDefault":true,"chatResourcesEnabledByDefault":false,"theme":"system","colorTheme":"default","forYouCoverId":null,"captureNetworkBodiesRemaining":0,"memoryInitialized":true}"""

private fun testPreferences(): UserPreferences = Json.decodeFromString(TEST_PREFERENCES)

private val MemberPreferencesModel.state
    get() = uiState.value

private fun httpError(code: Int, errorCode: String? = null, retryAfterSeconds: Long? = null) =
    ApiFailure.Http(code, errorCode, null, retryAfterSeconds)

private fun conflictError() = httpError(409, "CONFLICT")

private fun badRequestError() = httpError(400, "BAD_REQUEST")

private fun offlineError() = ApiFailure.Network(ConnectException("offline"))

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun TestScope.advance(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
}

private fun MemberPreferencesModelTest.Service.failWithConflict(
    predicate: (UpdatePreferencesRequest) -> Boolean = { true },
    before: suspend () -> Unit = {},
): suspend (UpdatePreferencesRequest) -> UserPreferences {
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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MemberPreferencesModelTest {
    internal class Service : MemberPreferencesService {
        var stored = testPreferences()
        val requests = mutableListOf<UpdatePreferencesRequest>()
        var load: suspend () -> UserPreferences = { stored }
        var write: suspend (UpdatePreferencesRequest) -> UserPreferences = { request ->
            stored =
                stored.copy(
                    theme =
                        request.theme?.let { UserPreferencesTheme.valueOf(it.name) }
                            ?: stored.theme,
                    colorTheme =
                        request.colorTheme?.let { UserPreferencesColorTheme.valueOf(it.name) }
                            ?: stored.colorTheme,
                    locale =
                        request.locale?.let { UserPreferencesLocale.valueOf(it.name) }
                            ?: stored.locale,
                    timezone = request.timezone ?: stored.timezone,
                )
            stored
        }

        override suspend fun preferences() = load()

        override suspend fun updatePreferences(update: UpdatePreferencesRequest): UserPreferences {
            requests += update
            return write(update)
        }
    }

    @Test
    fun preferenceRefreshKeepsConfirmedDataThroughTwoRetries() {
        check { model, service, _ ->
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val confirmed = model.state.confirmed
            val attempts = mutableListOf<Long>()
            service.load = {
                attempts += currentTime
                throw httpError(503, retryAfterSeconds = if (attempts.size == 1) 0L else null)
            }
            val started = currentTime
            model.refresh()
            runCurrent()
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

            service.load = { confirmed.copy(locale = UserPreferencesLocale.JA_JP) }
            model.refresh()
            runCurrent()
            assertEquals(UserPreferencesLocale.JA_JP, model.state.confirmed.locale)
        }
    }

    @Test
    fun absentPaletteAndUnavailableSavedLocaleHaveDisplayDefaultsWithoutAWrite() {
        val service =
            Service().apply {
                stored =
                    stored.copy(
                        colorTheme = null,
                        locale = UserPreferencesLocale.JA_JP,
                        supportedLocales = listOf(UserPreferencesSupportedLocalesItem.EN_US),
                    )
            }
        check(service) { model, api, _ ->
            runCurrent()
            assertEquals(UserPreferencesColorTheme.DEFAULT, model.state.colorTheme)
            assertEquals(UserPreferencesLocale.EN_US, model.state.locale)
            assertNull(model.state.confirmed.colorTheme)
            model.selectLocale(UserPreferencesLocale.ZH_HANT)
            runCurrent()
            assertTrue(api.requests.isEmpty())
            assertEquals(UserPreferencesLocale.JA_JP, api.stored.locale)
        }
    }

    @Test
    fun missingServerTimezoneCanConfirmTheExistingLocalZone() = check { model, api, _ ->
        val timezone = model.state.timezone
        model.selectTimezone(timezone)
        runCurrent()
        assertTrue(api.requests.isEmpty())

        model.selectTimezone(timezone, missingOnServer = true)
        runCurrent()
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

            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(confirmed, model.state.timezone)
            assertNull(model.state.pending)
            assertEquals(listOf("Asia/Tokyo"), api.requests.map { it.timezone })

            api.write = save
            model.selectTimezone("Asia/Shanghai")
            runCurrent()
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
        model.selectTimezone("Asia/Tokyo")
        runCurrent()
        model.selectTimezone("Asia/Shanghai")
        model.selectTheme(UserPreferencesTheme.DARK)
        release.complete(Unit)
        runCurrent()

        assertEquals(
            listOf(
                UpdatePreferencesRequest(timezone = "Asia/Tokyo"),
                UpdatePreferencesRequest(
                    timezone = "Asia/Shanghai",
                    theme = UpdatePreferencesRequestTheme.DARK,
                ),
            ),
            api.requests,
        )
        assertEquals("Asia/Shanghai", api.stored.timezone)
        assertEquals(UserPreferencesTheme.DARK, api.stored.theme)
        assertNull(model.state.pending)
    }

    @Test
    fun rejectedTimezonePreservesThePreviousScheduleRepair() = check { model, api, _ ->
        val save = api.failWithConflict()
        model.selectTimezone("Asia/Tokyo")
        runCurrent()
        assertEquals("Asia/Tokyo", model.state.confirmed.timezone)
        assertEquals(PreferenceStatus.SaveFailed, model.state.status)

        api.write = { update ->
            if (update.timezone == "Asia/Shanghai") throw badRequestError()
            save(update)
        }
        model.selectTimezone("Asia/Shanghai")
        runCurrent()

        assertTrue(model.state.timezoneScheduleUpdatePending)
        assertEquals(2, api.requests.size)
        model.selectTimezone(model.state.timezone)
        runCurrent()

        assertEquals(
            listOf("Asia/Tokyo", "Asia/Shanghai", "Asia/Tokyo"),
            api.requests.map { it.timezone },
        )
        assertEquals("Asia/Tokyo", model.state.timezone)
        assertNull(model.state.pending)
    }

    @Test
    fun heldSaveKeepsTheLatestChoicesAndSerializesTheNextPatch() {
        val gate = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                val apply = write
                write = {
                    gate.await()
                    apply(it)
                }
            }
        check(service) { model, api, _ ->
            model.selectLocale(UserPreferencesLocale.ZH_HANT)
            runCurrent()
            assertEquals(PreferenceStatus.Saving, model.state.status)
            assertEquals(UserPreferencesLocale.ZH_HANT, model.state.locale)
            assertEquals(UserPreferencesLocale.EN_US, model.state.confirmed.locale)
            model.refresh()
            model.selectColorTheme(UserPreferencesColorTheme.BERRY_BLUSH)
            model.selectLocale(UserPreferencesLocale.JA_JP)
            model.selectLocale(UserPreferencesLocale.ZH_HANS)
            assertEquals(PreferenceStatus.Saving, model.state.status)
            assertEquals(UserPreferencesLocale.ZH_HANS, model.state.locale)
            assertEquals(1, api.requests.size)
            gate.complete(Unit)
            runCurrent()
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(UserPreferencesLocale.ZH_HANS, model.state.confirmed.locale)
            assertEquals(UserPreferencesColorTheme.BERRY_BLUSH, model.state.confirmed.colorTheme)
            assertEquals(2, api.requests.size)
            assertNull(api.requests.first().colorTheme)
            assertNull(api.requests.last().theme)
            assertNull(api.requests.last().timezone)
        }
    }

    @Test
    fun ambiguousAppearanceSaveKeepsTheLocalValueAndOnlySavesTheNextEdit() =
        check { model, api, _ ->
            val commit = api.write
            var reads = 0
            api.load = { api.stored.also { reads++ } }
            api.write = { throw ApiFailure.IncompatibleResponse() }
            model.selectColorTheme(UserPreferencesColorTheme.BERRY_BLUSH)
            runCurrent()

            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(
                UserPreferencesColorTheme.BERRY_BLUSH,
                model.state.localSnapshot.colorTheme,
            )
            assertEquals(UserPreferencesColorTheme.DEFAULT, model.state.confirmed.colorTheme)
            assertNull(model.state.pending)
            assertTrue(model.notices.value.single().keptAppearance)
            assertFalse(model.notices.value.single().rolledBack)
            assertEquals(0, reads)

            api.write = commit
            model.selectLocale(UserPreferencesLocale.JA_JP)
            runCurrent()
            assertEquals(
                listOf(
                    UpdatePreferencesRequest(
                        colorTheme = UpdatePreferencesRequestColorTheme.BERRY_BLUSH,
                    ),
                    UpdatePreferencesRequest(locale = UpdatePreferencesRequestLocale.JA_JP),
                ),
                api.requests,
            )
            assertEquals(
                UserPreferencesColorTheme.BERRY_BLUSH,
                model.state.localSnapshot.colorTheme,
            )
            assertEquals(UserPreferencesLocale.JA_JP, model.state.confirmed.locale)
            assertEquals(0, reads)
            assertEquals(1, model.notices.value.size)
        }

    @Test
    fun timezoneConflictAcknowledgesEverySavedFieldAndRetriesOnlyTheSchedule() {
        val service = Service()
        val save = service.failWithConflict()
        check(service) { model, api, _ ->
            val read = CompletableDeferred<Unit>()
            api.load = {
                read.await()
                api.stored
            }
            model.refresh()
            runCurrent()
            model.selectTheme(UserPreferencesTheme.DARK)
            model.selectTimezone("Asia/Tokyo")
            read.complete(Unit)
            runCurrent()
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            assertEquals("Asia/Tokyo", api.stored.timezone)
            assertEquals(UserPreferencesTheme.DARK, api.stored.theme)

            api.stored = api.stored.copy(theme = UserPreferencesTheme.LIGHT)
            api.write = save
            model.selectTimezone(model.state.timezone)
            runCurrent()

            assertEquals(
                listOf(
                    UpdatePreferencesRequest(
                        timezone = "Asia/Tokyo",
                        theme = UpdatePreferencesRequestTheme.DARK,
                    ),
                    UpdatePreferencesRequest(timezone = "Asia/Tokyo"),
                ),
                api.requests,
            )
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(UserPreferencesTheme.DARK, model.state.confirmed.theme)
            assertEquals(UserPreferencesTheme.LIGHT, api.stored.theme)
            assertNull(model.state.pending)

            model.refresh()
            runCurrent()
            assertEquals(UserPreferencesTheme.LIGHT, model.state.confirmed.theme)
        }
    }

    @Test
    fun newerTimezoneSavesAfterAnEarlierScheduleConflict() = check { model, api, _ ->
        val release = CompletableDeferred<Unit>()
        api.failWithConflict(predicate = { it.timezone == "Asia/Tokyo" }) { release.await() }
        model.selectTimezone("Asia/Tokyo")
        runCurrent()
        model.selectTimezone("Asia/Seoul")
        model.selectTimezone("Asia/Shanghai")
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf("Asia/Tokyo", "Asia/Shanghai"), api.requests.map { it.timezone })
        assertEquals("Asia/Shanghai", api.stored.timezone)
        assertEquals("Asia/Shanghai", model.state.confirmed.timezone)
        assertNull(model.state.pending)
    }

    @Test
    fun queuedAppearanceSavesIndependentlyOfTheAcknowledgedScheduleRepair() =
        check { model, api, _ ->
            val release = CompletableDeferred<Unit>()
            var reads = 0
            api.load = { api.stored.also { reads++ } }
            api.failWithConflict(predicate = { it.timezone == "Asia/Tokyo" }) { release.await() }
            model.selectTimezone("Asia/Tokyo")
            runCurrent()
            model.selectTheme(UserPreferencesTheme.DARK)
            release.complete(Unit)
            runCurrent()

            assertEquals(
                listOf(
                    UpdatePreferencesRequest(timezone = "Asia/Tokyo"),
                    UpdatePreferencesRequest(theme = UpdatePreferencesRequestTheme.DARK),
                ),
                api.requests,
            )
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals("Asia/Tokyo", model.state.confirmed.timezone)
            assertEquals(UserPreferencesTheme.DARK, api.stored.theme)
            assertEquals(0, reads)

            api.stored = api.stored.copy(timezone = "Asia/Shanghai")
            model.refresh()
            runCurrent()
            assertEquals(1, reads)
            assertEquals("Asia/Shanghai", model.state.timezone)
            assertNull(model.state.pending)
        }

    @Test
    fun appearanceEditCanProceedAfterAnOlderScheduleRepairIsThrottled() = check { model, api, _ ->
        val save = api.failWithConflict()
        model.selectTimezone("Asia/Tokyo")
        runCurrent()
        val throttle = CompletableDeferred<Unit>()
        api.write = { update ->
            if (update.timezone != null) {
                throttle.await()
                throw httpError(429, retryAfterSeconds = 10)
            }
            save(update)
        }
        model.selectTimezone(model.state.timezone)
        runCurrent()
        model.selectTheme(UserPreferencesTheme.DARK)
        throttle.complete(Unit)
        runCurrent()

        assertEquals(3, api.requests.size)
        assertEquals(
            UpdatePreferencesRequest(theme = UpdatePreferencesRequestTheme.DARK),
            api.requests.last(),
        )
        assertEquals(UserPreferencesTheme.DARK, model.state.confirmed.theme)
        assertTrue(model.state.timezoneScheduleUpdatePending)
        advance(10_000)
        assertEquals(3, api.requests.size)
    }

    @Test
    fun timezoneConflictRetryRespectsANewerSavedTimezone() {
        val service = Service()
        val save = service.failWithConflict()
        check(service) { model, api, _ ->
            model.selectTimezone("Asia/Tokyo")
            runCurrent()
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)

            api.stored = api.stored.copy(timezone = "Asia/Shanghai")
            api.write = save
            model.selectTimezone(model.state.timezone)
            runCurrent()

            assertEquals(listOf(UpdatePreferencesRequest(timezone = "Asia/Tokyo")), api.requests)
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals("Asia/Shanghai", model.state.timezone)
            assertNull(model.state.pending)
        }
    }

    @Test
    fun lostTimezoneWriteResponseRollsBackAndNormalRefreshAdoptsTheServerValue() =
        check { model, api, _ ->
            val original = model.state.timezone
            val commit = api.write
            var reads = 0
            api.load = { api.stored.also { reads++ } }
            api.write = { request ->
                val _ = commit(request)
                throw IOException("response lost")
            }
            model.selectTimezone("Asia/Tokyo")
            runCurrent()
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(original, model.state.timezone)
            assertFalse(model.state.timezoneScheduleUpdatePending)
            assertNull(model.state.pending)
            assertTrue(model.notices.value.single().timezoneOnly)
            assertEquals(0, reads)
            model.refresh()
            runCurrent()

            assertEquals("Asia/Tokyo", model.state.timezone)
            assertEquals(1, reads)
            assertEquals(listOf(UpdatePreferencesRequest(timezone = "Asia/Tokyo")), api.requests)
        }

    @Test
    fun choicesQueuedDuringAReadOnlySendTheLastValue() {
        check { model, api, _ ->
            val read = CompletableDeferred<Unit>()
            api.load = {
                read.await()
                api.stored
            }
            model.refresh()
            runCurrent()
            model.selectTheme(UserPreferencesTheme.DARK)
            model.selectTheme(UserPreferencesTheme.LIGHT)
            model.selectTimezone("Asia/Tokyo")
            model.selectTimezone("Asia/Shanghai")
            runCurrent()
            assertEquals(UserPreferencesTheme.LIGHT, model.state.theme)
            assertEquals("Asia/Shanghai", model.state.timezone)
            assertEquals("UTC", model.state.confirmed.timezone)
            assertTrue(api.requests.isEmpty())

            read.complete(Unit)
            runCurrent()
            assertEquals(UserPreferencesTheme.LIGHT, model.state.confirmed.theme)
            assertEquals(UpdatePreferencesRequestTheme.LIGHT, api.requests.single().theme)
            assertEquals("Asia/Shanghai", api.requests.single().timezone)
            assertEquals("Asia/Shanghai", model.state.confirmed.timezone)
        }
    }

    @Test
    fun throttledLocaleSaveHonorsRetryAfterThenRollsBack() = check { model, api, _ ->
        val confirmed = model.state.locale
        val writes = mutableListOf<Long>()
        var reads = 0
        api.load = { api.stored.also { reads++ } }
        api.write = {
            writes += currentTime
            throw httpError(429, retryAfterSeconds = 2L)
        }
        model.selectLocale(UserPreferencesLocale.JA_JP)
        advance(3_999)
        assertEquals(UserPreferencesLocale.JA_JP, model.state.locale)
        assertEquals(listOf(0L, 2_000L), writes)

        advance(1)
        assertEquals(listOf(0L, 2_000L, 4_000L), writes)
        assertEquals(confirmed, model.state.locale)
        assertNull(model.state.pending)
        assertTrue(model.notices.value.single().rolledBack)
        assertEquals(0, reads)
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
            model.selectLocale(UserPreferencesLocale.JA_JP)
            runCurrent()
            model.selectTheme(UserPreferencesTheme.DARK)
            advance(9_999)
            assertEquals(listOf(0L), writes)
            assertEquals(UserPreferencesTheme.DARK, model.state.theme)

            advance(1)
            assertEquals(listOf(0L, 10_000L), writes)
            assertEquals(
                UpdatePreferencesRequest(
                    locale = UpdatePreferencesRequestLocale.JA_JP,
                    theme = UpdatePreferencesRequestTheme.DARK,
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
        model.selectLocale(UserPreferencesLocale.JA_JP)
        advance(2_000)
        model.selectTheme(UserPreferencesTheme.DARK)
        secondWrite.complete(Unit)
        runCurrent()

        advance(4_000)
        assertEquals(listOf(0L, 2_000L, 4_000L), writes)
        assertEquals(confirmed, model.state.locale)
        assertEquals(UserPreferencesTheme.DARK, model.state.localSnapshot.theme)
        assertNull(model.state.pending)
    }

    @Test
    fun sharedAppearanceReadsCanonicalModeAndKeepsLocalModeOnRejection() =
        check(Service().apply { stored = stored.copy(theme = null) }) { model, api, _ ->
            assertEquals(UserPreferencesTheme.SYSTEM, model.state.theme)
            assertTrue(api.requests.isEmpty())

            api.stored = api.stored.copy(theme = UserPreferencesTheme.DARK)
            model.refresh()
            runCurrent()
            assertEquals(UserPreferencesTheme.DARK, model.state.confirmed.theme)

            val save = api.write
            api.write = { throw badRequestError() }
            model.selectTheme(UserPreferencesTheme.LIGHT)
            runCurrent()
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(UserPreferencesTheme.LIGHT, model.state.localSnapshot.theme)
            assertEquals(UserPreferencesTheme.DARK, model.state.confirmed.theme)
            assertNull(model.state.pending)
            val notice = model.notices.value.single()
            assertFalse(notice.rolledBack)
            assertTrue(notice.keptAppearance)
            assertEquals(
                UpdatePreferencesRequest(theme = UpdatePreferencesRequestTheme.LIGHT),
                api.requests.single(),
            )

            api.write = save
            model.selectLocale(UserPreferencesLocale.JA_JP)
            runCurrent()
            assertNull(api.requests.last().theme)
            assertEquals(UserPreferencesTheme.LIGHT, model.state.theme)
            model.refresh()
            runCurrent()
            assertEquals(UserPreferencesTheme.DARK, model.state.theme)
        }

    @Test
    fun retiredOwnerRejectsNonCooperativeLateReadAndOldUiActions() {
        val gate = CompletableDeferred<Unit>()
        val service =
            Service().apply {
                load = {
                    withContext(NonCancellable) { gate.await() }
                    stored.copy(locale = UserPreferencesLocale.JA_JP)
                }
            }
        check(service) { model, api, store ->
            model.refresh()
            runCurrent()
            store.clear()
            gate.complete(Unit)
            runCurrent()
            assertEquals(UserPreferencesLocale.EN_US, model.state.confirmed.locale)
            model.selectColorTheme(UserPreferencesColorTheme.GOLDEN_HOUR)
            model.selectTheme(UserPreferencesTheme.DARK)
            model.selectTimezone(model.state.timezone)
            runCurrent()
            assertTrue(api.requests.isEmpty())
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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
            model.refresh()
            runCurrent()
            assertEquals(PreferenceStatus.RefreshFailed, model.state.status)
            assertEquals(confirmed, model.state.confirmed)
            advance(6_000L)
            assertEquals(1, reads)
        }

    @Test
    fun ambiguousScheduleRepairKeepsTheAcknowledgedTimezoneAndRequiresAnotherExplicitRetry() =
        check { model, service, _ ->
            val commit = service.failWithConflict()
            model.selectTimezone("Asia/Tokyo")
            runCurrent()
            assertTrue(model.state.timezoneScheduleUpdatePending)

            service.write = { throw IOException("repair response lost") }
            model.selectTimezone(model.state.timezone)
            runCurrent()
            assertEquals(2, service.requests.size)

            service.stored = service.stored.copy(timezone = "Asia/Shanghai")
            service.write = commit
            advance(10_000)
            assertEquals("Asia/Tokyo", model.state.timezone)
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals(2, service.requests.size)

            model.selectTimezone(model.state.timezone)
            runCurrent()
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
            var reads = 0
            service.write = { request ->
                if (request.locale == UpdatePreferencesRequestLocale.JA_JP) {
                    firstWrite.await()
                    val _ = commit(request)
                    throw IOException("response lost")
                }
                commit(request)
            }
            service.load = { service.stored.also { reads++ } }

            model.selectLocale(UserPreferencesLocale.JA_JP)
            runCurrent()
            assertNull(model.pendingForWorkspaceRestore())
            model.selectLocale(UserPreferencesLocale.EN_US)
            assertEquals(UserPreferencesLocale.EN_US, model.pendingForWorkspaceRestore()?.locale)
            assertEquals(UserPreferencesLocale.EN_US, model.state.locale)
            firstWrite.complete(Unit)
            runCurrent()
            assertEquals(0, reads)

            assertEquals(
                listOf(UpdatePreferencesRequestLocale.JA_JP, UpdatePreferencesRequestLocale.EN_US),
                service.requests.map { it.locale },
            )
            assertEquals(UserPreferencesLocale.EN_US, service.stored.locale)
            assertEquals(UserPreferencesLocale.EN_US, model.state.confirmed.locale)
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
        model.showSettings(false)
        runCurrent()
        assertEquals(listOf(610_000L, 1_210_000L), attempts)

        advance(600_000)
        assertEquals(listOf(610_000L, 1_210_000L, 1_810_000L), attempts)
    }

    @Test
    fun lateReadCannotPublishAndDueRefreshWaitsForThePendingWrite() = check { model, service, _ ->
        val readGate = CompletableDeferred<Unit>()
        val writeGate = CompletableDeferred<Unit>()
        var reads = 0
        service.load = {
            if (++reads == 1) {
                withContext(NonCancellable) { readGate.await() }
                service.stored.copy(locale = UserPreferencesLocale.JA_JP)
            } else service.stored
        }
        val persist = service.write
        service.write = { update ->
            writeGate.await()
            persist(update)
        }
        model.foreground(true)
        advance(600_000)
        assertEquals(1, reads)

        model.showSettings(true)
        model.selectLocale(UserPreferencesLocale.ZH_HANT)
        model.showSettings(false)
        runCurrent()
        assertEquals(UserPreferencesLocale.ZH_HANT, model.state.locale)
        assertTrue(service.requests.isEmpty())
        readGate.complete(Unit)
        runCurrent()
        assertEquals(UserPreferencesLocale.EN_US, model.state.confirmed.locale)
        assertEquals(1, service.requests.size)
        assertEquals(1, reads)
        writeGate.complete(Unit)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(UserPreferencesLocale.ZH_HANT, model.state.confirmed.locale)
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
            model.showSettings(false)
            runCurrent()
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
        model.selectLocale(UserPreferencesLocale.JA_JP)
        runCurrent()
        assertEquals(UserPreferencesLocale.JA_JP, model.state.confirmed.locale)
        advanceTimeBy(1_000)
        model.showSettings(false)
        runCurrent()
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
            var reads = 0
            service.load = { service.stored.also { reads++ } }
            model.foreground(true)
            model.showSettings(true)
            model.selectLocale(UserPreferencesLocale.JA_JP)
            runCurrent()
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertEquals(UserPreferencesLocale.EN_US, model.state.locale)
            assertTrue(model.notices.value.single().rolledBack)
            assertNull(model.pendingForWorkspaceRestore())
            assertEquals(0, reads)

            model.showSettings(false)
            advance(599_999)
            assertEquals(0, reads)
            advance(1)
            assertEquals(1, reads)
            assertEquals(1, service.requests.size)
            assertEquals(UserPreferencesLocale.JA_JP, model.state.confirmed.locale)
            assertNull(model.state.pending)
        }

    @Test
    fun foregroundRefreshContinuesWhileTimezoneScheduleRepairWaitsForRetry() =
        check { model, service, _ ->
            service.failWithConflict()
            model.foreground(true)
            model.showSettings(true)
            model.selectTimezone("Asia/Tokyo")
            runCurrent()
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            model.showSettings(false)

            service.load = { throw offlineError() }
            advance(606_000)
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals(1, service.requests.size)

            service.load = { service.stored }
            service.stored = service.stored.copy(locale = UserPreferencesLocale.JA_JP)
            advance(600_000)
            assertEquals(UserPreferencesLocale.JA_JP, model.state.confirmed.locale)
            assertTrue(model.state.timezoneScheduleUpdatePending)
            assertEquals(PreferenceStatus.SaveFailed, model.state.status)
            assertEquals(1, service.requests.size)

            service.stored = service.stored.copy(timezone = "Asia/Shanghai")
            advance(600_000)
            assertEquals("Asia/Shanghai", model.state.timezone)
            assertEquals(PreferenceStatus.Ready, model.state.status)
            assertNull(model.state.pending)
            assertEquals(1, service.requests.size)
        }

    @Test
    fun retryingAScheduleLeavesOtherSettingsAndLocalAppearanceInPlace() = check { model, api, _ ->
        val save = api.write
        api.write = { throw IOException("response lost") }
        model.foreground(true)
        model.showSettings(true)
        model.selectTheme(UserPreferencesTheme.DARK)
        runCurrent()

        api.write = save
        api.failWithConflict()
        model.selectTimezone("Asia/Tokyo")
        runCurrent()

        val verifyTimezone = CompletableDeferred<Unit>()
        api.stored = api.stored.copy(locale = UserPreferencesLocale.JA_JP)
        api.load = {
            verifyTimezone.await()
            api.stored
        }
        api.write = save
        model.selectTimezone(model.state.timezone)
        runCurrent()
        model.foreground(false)
        verifyTimezone.complete(Unit)
        runCurrent()

        assertEquals(3, api.requests.size)
        assertEquals(UpdatePreferencesRequest(timezone = "Asia/Tokyo"), api.requests.last())
        assertEquals(UserPreferencesTheme.DARK, model.state.localSnapshot.theme)
        assertEquals(UserPreferencesLocale.EN_US, model.state.locale)
        assertFalse(model.state.timezoneScheduleUpdatePending)
    }

    @Test
    fun cancelledRefreshKeepsTimezoneScheduleRepairAvailableToRetry() = check { model, service, _ ->
        val save = service.failWithConflict()
        model.foreground(true)
        model.showSettings(true)
        model.selectTimezone("Asia/Tokyo")
        runCurrent()
        model.showSettings(false)

        val lateRead = CompletableDeferred<Unit>()
        var reads = 0
        service.load = {
            if (++reads == 1) {
                withContext(NonCancellable) { lateRead.await() }
                service.stored.copy(timezone = "Asia/Shanghai")
            } else service.stored
        }
        advance(600_000)
        assertEquals(1, reads)

        model.showSettings(true)
        assertEquals(PreferenceStatus.SaveFailed, model.state.status)
        assertTrue(model.state.timezoneScheduleUpdatePending)
        service.write = save
        model.selectTimezone(model.state.timezone)
        assertEquals(1, service.requests.size)
        lateRead.complete(Unit)
        runCurrent()

        assertEquals(2, reads)
        assertEquals(listOf("Asia/Tokyo", "Asia/Tokyo"), service.requests.map { it.timezone })
        assertEquals("Asia/Tokyo", model.state.timezone)
        assertEquals(PreferenceStatus.Ready, model.state.status)
        assertNull(model.state.pending)
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun check(
    service: MemberPreferencesModelTest.Service = MemberPreferencesModelTest.Service(),
    block:
        suspend TestScope.(
            MemberPreferencesModel,
            MemberPreferencesModelTest.Service,
            ViewModelStore,
        ) -> Unit,
) = runTest {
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
