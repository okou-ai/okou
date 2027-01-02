@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.*
import ai.okou.android.settings.DefaultModelNotice as Notice
import ai.okou.android.settings.ModelEffort as Effort
import ai.okou.android.state.SettingsDestination as Dest
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

private const val MODELS_PATH = "/api/v2/models"
private const val PREF_PATH = "/api/user-model-preference"
private const val GPT = "gpt-test"
private const val CLAUDE = "claude-test"

private val DefaultModelSettings.ui
    get() = state.value

private fun gate() = CompletableDeferred<Unit>()

private fun jsonObj(vararg pairs: Pair<String, JsonElement>) = JsonObject(pairs.toMap())

private fun jp(value: String) = JsonPrimitive(value)

private fun DefaultModelApiFixture.setModelEffort(model: String, effort: String) {
    val settings = preference.getValue("modelSettings").jsonObject
    val updated = JsonObject(settings + (model to jsonObj("effort" to jp(effort))))
    preference = JsonObject(preference + ("modelSettings" to updated))
}

private fun DefaultModelApiFixture.updatedAt(time: String) {
    preference = JsonObject(preference + ("updatedAt" to jp(time)))
}

private fun DefaultModelService.onModels(fn: suspend () -> UserModelCatalog) =
    object : DefaultModelService by this {
        override suspend fun userModels() = fn()
    }

private fun DefaultModelService.onUpdate(
    fn: suspend (DefaultModelPreferenceUpdate) -> DefaultModelPreference,
) =
    object : DefaultModelService by this {
        override suspend fun updateDefaultModelPreference(
            onAttemptFailed: () -> Unit,
            prepare: () -> DefaultModelPreferenceUpdate?,
        ) = fn(checkNotNull(prepare()))
    }

private fun DefaultModelSettings.openOverview() {
    showSettings(Dest.Overview)
    foreground(true)
}

private suspend fun DefaultModelSettings.await(p: (DefaultModelState) -> Boolean) = state.first(p)

private suspend fun DefaultModelSettings.awaitSettled() = await { it.pending == null }

private suspend fun DefaultModelSettings.openWithModels(): DefaultModelState {
    openOverview()
    return await { it.options != null && it.confirmedSelectionKnown }
}

internal abstract class DefaultModelSettingsTestFixture {
    @get:Rule val temporary = TemporaryFolder()

    protected fun TestScope.model(
        api: SettingsTestApi,
        store: DefaultModelStore = temporary.modelStore(backgroundScope),
        scope: CoroutineScope = backgroundScope,
        identity: WorkspaceIdentity = api.identity,
        service: DefaultModelService = api.service,
        onFailure: (Exception) -> Unit = { throw it },
    ) =
        DefaultModelSettings(
            scope,
            service,
            identity,
            store,
            { true },
            { currentTime },
            clock = TimeSource.Monotonic,
            onFailure = onFailure,
        )
}

internal class DefaultModelTokenTest : DefaultModelSettingsTestFixture() {
    @Test
    fun removalDuringTokenLookupWithdrawsTheUnsentChoice() =
        checkTokenWait(renew = false, remove = true)

    @Test
    fun removalDuringTokenRenewalWithdrawsTheRejectedChoice() =
        checkTokenWait(renew = true, remove = true)

    @Test fun renewalStillSendsAReconnectableChoice() = checkTokenWait(renew = true, remove = false)

    private class GatedTokens : WorkspaceTokenProvider {
        val held = SuspendGate()
        val holdLookup = AtomicBoolean(false)
        @Volatile private var current = "fixture-token"

        override suspend fun token(): String {
            if (holdLookup.getAndSet(false)) held.hold()
            return current
        }

        override suspend fun renew(rejectedToken: String): String {
            held.hold()
            current = "renewed-token"
            return current
        }
    }

    private fun checkTokenWait(renew: Boolean, remove: Boolean) {
        val tokens = GatedTokens()
        val fixture = DefaultModelApiFixture(MockApiCommands())
        val attempts = CopyOnWriteArrayList<JsonElement>()
        fixture.commands.interceptCommandPath(PREF_PATH, "PUT") {
            attempts += it.jsonBody().getValue("selectedModel")
            if (attempts.size == 1 && renew) {
                "{}".toJsonResponse(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1")
            } else null
        }
        runSettingsApiTest({ fixture.commands.commandResponse(it) }, tokens = tokens) { api ->
            val m = model(api)
            val _ = m.openWithModels()
            completeOnExit(tokens.held.release) {
                tokens.holdLookup.set(!renew)
                m.select(CLAUDE)
                tokens.held.started.await()
                fixture.onlyAuto = remove
                fixture.reconnectRequired = !remove
                m.invalidateRealtime(true)
                if (remove) {
                    val removed = m.await { it.options?.choices?.isEmpty() == true }
                    assertNull(removed.pending)
                    assertEquals(Notice.SaveRolledBack, removed.saveFeedback?.value)
                    fixture.onlyAuto = false
                    m.invalidateRealtime(true)
                    val _ = m.await { it.options?.selectableChoice(CLAUDE) != null }
                    m.select(null)
                } else {
                    val _ = m.await { it.selected?.reconnectRequired == true }
                }
            }
            val saved = m.awaitSettled()
            val selected = if (remove) JsonNull else jp(CLAUDE)
            assertEquals(if (renew) listOf(jp(CLAUDE), selected) else listOf(selected), attempts)
            assertEquals(selected, fixture.writes.single()["selectedModel"])
            assertEquals(if (remove) "auto" else CLAUDE, saved.selectedModel)
            assertNull(saved.saveFeedback)
        }
    }

    @Test
    fun restrictionDuringBackoffRetiresTheRenewedSaveEvenIfTheModelReturns() =
        checkRenewedRetry(restrict = true)

    @Test
    fun renewedSaveKeepsItsRetryDeadlineAndDoesNotRestoreTheDroppedEffort() =
        checkRenewedRetry(restrict = false)

    private fun checkRenewedRetry(restrict: Boolean) {
        val tokens = GatedTokens()
        val fixture = DefaultModelApiFixture(MockApiCommands())
        val attempts = CopyOnWriteArrayList<JsonObject>()
        fixture.commands.interceptCommandPath(PREF_PATH, "PUT") {
            attempts += it.jsonBody()
            when (attempts.size) {
                1 -> "{}".toJsonResponse(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1")
                2 -> "{}".toJsonResponse(429).setHeader("Retry-After", "9")
                else -> null
            }
        }
        runSettingsApiTest({ fixture.commands.commandResponse(it) }, tokens = tokens) { api ->
            // Keep catalog I/O outside the virtual retry window.
            fixture.gptUltraAvailable = true
            val initial = api.service.userModels()
            fixture.gptUltraAvailable = false
            val reduced = api.service.userModels()
            val restricted =
                if (restrict) {
                    fixture.planRestricted = true
                    api.service.userModels()
                } else null
            var catalog = initial
            val limited = gate()
            val m =
                model(api, service = api.service.onModels { catalog }) {
                    assertEquals(429, (it as ApiFailure.Http).status)
                    limited.complete(Unit)
                }
            val _ = m.openWithModels()
            completeOnExit(tokens.held.release) {
                m.effort(Effort.ULTRA)
                m.fast(true)
                tokens.held.started.await()
                catalog = reduced
                runStep { m.invalidateRealtime(true) }
            }
            limited.await()
            val fast = jsonObj("selectedModel" to jp(GPT), "serviceTier" to jp("priority"))
            val patch = jsonObj("model" to jp(GPT), "effort" to jp("ultra"))
            val original = JsonObject(fast + ("modelSettingsPatch" to patch))
            assertEquals(listOf(original, fast), attempts)
            assertEquals(DefaultModelPreferenceUpdate(GPT, ModelServiceTier.PRIORITY), m.ui.pending)
            advanceAndRun(1_000)
            if (restricted != null) {
                catalog = restricted
                runStep { m.invalidateRealtime(true) }
                assertNull(m.ui.pending)
                assertEquals(Notice.SaveRolledBack, m.ui.saveFeedback?.value)
            }
            catalog = initial
            runStep { m.invalidateRealtime(true) }
            if (restricted != null) {
                advanceAndRun(17_000)
                assertEquals(listOf(original, fast), attempts)
                assertFalse(m.ui.fast)
                assertNull(m.ui.pending)
            } else {
                advanceAndRun(7_999)
                assertEquals(listOf(original, fast), attempts)
                advanceAndRun(1)
                val saved = m.awaitSettled()
                assertEquals(9_000L, currentTime)
                assertEquals(listOf(original, fast, fast), attempts)
                assertTrue(saved.fast)
                assertNull(saved.saveFeedback)
            }
        }
    }
}

internal class DefaultModelSaveEligibilityTest : DefaultModelSettingsTestFixture() {
    private enum class Rejection {
        BeforeRefresh,
        AfterRefresh,
        AfterEviction,
    }

    private val claude = DefaultModelPreferenceUpdate(CLAUDE, null)
    private val fastUltra =
        DefaultModelPreferenceUpdate(
            GPT,
            ModelServiceTier.PRIORITY,
            ModelSettingsPatch(GPT, Effort.ULTRA),
        )

    @Test
    fun missingAndRestrictedChoicesCannotReplaceTheDefaultButAutoCan() =
        withDefaultModel { api, fixture ->
            fixture.planRestricted = true
            val m = model(api)
            val _ = m.openWithModels()
            m.select("missing-model")
            assertNull(m.ui.pending)
            m.select(CLAUDE)
            assertNull(m.ui.pending)
            assertEquals(GPT, m.ui.selectedModel)
            m.select(null)
            assertEquals("auto", m.awaitSettled().selectedModel)
            assertEquals(JsonNull, fixture.writes.single()["selectedModel"])
        }

    @Test fun removedModelStopsRetrying() = checkExcluded { onlyAuto = true }

    @Test fun restrictedModelStopsRetrying() = checkExcluded { planRestricted = true }

    @Test
    fun restrictionDuringTheRequestStopsRetriesOnceTheRejectionArrives() =
        checkExcluded(Rejection.AfterRefresh) { planRestricted = true }

    @Test
    fun evictionDoesNotReviveRetriesForARestrictedModel() =
        checkExcluded(Rejection.AfterEviction) { planRestricted = true }

    private fun checkExcluded(
        rejection: Rejection = Rejection.BeforeRefresh,
        change: DefaultModelApiFixture.() -> Unit,
    ) = withDefaultModel { api, fixture ->
        val initial = api.service.userModels()
        fixture.change()
        val refreshed = api.service.userModels()
        val response = if (rejection == Rejection.BeforeRefresh) null else gate()
        val writes = mutableListOf<Pair<Long, DefaultModelPreferenceUpdate>>()
        var reads = 0
        val service =
            api.service
                .onModels { if (++reads == 1) initial else refreshed }
                .onUpdate {
                    writes += currentTime to it
                    response?.await()
                    throw httpError(429, retryAfter = 9)
                }
        val m = model(api, service = service) { assertEquals(429, (it as ApiFailure.Http).status) }
        val _ = m.openWithModels()
        runStep { m.select(CLAUDE) }
        advanceTimeBy(1_000)
        runStep { m.invalidateRealtime(true) }
        if (response != null) {
            if (rejection == Rejection.AfterEviction) m.evictCatalogOptions()
            assertEquals(claude, m.ui.pending)
            assertNull(m.ui.saveFeedback)
            runStep { response.complete(Unit) }
        }
        val afterRefresh = m.ui
        advanceAndRun(18_000)
        assertEquals(listOf(0L to claude), writes)
        assertEquals(2, reads)
        assertNull(afterRefresh.pending)
        assertEquals(GPT, afterRefresh.selectedModel)
        assertEquals(Notice.SaveRolledBack, afterRefresh.saveFeedback?.value)
    }

    @Test fun eligibleModelKeepsItsOptionsAndRetryDeadline() = checkRetry(fastUltra) {}

    @Test
    fun reconnectableModelRemainsEligible() = checkRetry(fastUltra) { reconnectRequired = true }

    @Test
    fun retryDropsUnsupportedSpeedAndKeepsEffort() =
        checkRetry(fastUltra.copy(serviceTier = null)) { gptFastAvailable = false }

    @Test
    fun retryDropsUnsupportedEffortAndKeepsSpeed() =
        checkRetry(fastUltra.copy(modelSettingsPatch = null)) { gptUltraAvailable = false }

    @Test
    fun temporaryEvictionKeepsTheExplicitModelAndValidatedEffort() =
        checkRetry(fastUltra.copy(serviceTier = null), evict = true)

    @Test
    fun evictionDoesNotRestoreAnUnsupportedEffortOnRetry() =
        checkRetry(DefaultModelPreferenceUpdate(GPT, null), evict = true) {
            gptUltraAvailable = false
        }

    @Test
    fun restoredEffortRemainsValidThroughEviction() =
        checkRetry(fastUltra.copy(serviceTier = null), evict = true, restore = true) {
            gptUltraAvailable = false
        }

    private fun checkRetry(
        retry: DefaultModelPreferenceUpdate,
        evict: Boolean = false,
        restore: Boolean = false,
        refresh: (DefaultModelApiFixture.() -> Unit)? = null,
    ) = withDefaultModel { api, fixture ->
        fixture.gptUltraAvailable = true
        val initial = api.service.userModels()
        var catalog = initial
        val refreshed = refresh?.let { change ->
            fixture.change()
            api.service.userModels()
        }
        val writes = mutableListOf<Pair<Long, DefaultModelPreferenceUpdate>>()
        val service =
            api.service
                .onModels { catalog }
                .onUpdate {
                    writes += currentTime to it
                    if (writes.size == 1) throw httpError(429, retryAfter = 9)
                    api.service.updateDefaultModelPreference { it }
                }
        val m = model(api, service = service) { assertEquals(429, (it as ApiFailure.Http).status) }
        val _ = m.openWithModels()
        runStep {
            m.effort(Effort.ULTRA)
            m.fast(true)
        }
        advanceTimeBy(1_000)
        if (refreshed != null) {
            catalog = refreshed
            runStep { m.invalidateRealtime(true) }
        }
        if (restore) {
            catalog = initial
            runStep { m.invalidateRealtime(true) }
        }
        if (evict) m.evictCatalogOptions()
        advanceAndRun(8_000)
        val saved = m.awaitSettled()
        assertEquals(listOf(0L to fastUltra, 9_000L to retry), writes)
        assertNull(saved.saveFeedback)
        assertEquals(retry.serviceTier, saved.record?.confirmed?.serviceTier)
        assertEquals(
            retry.modelSettingsPatch?.effort,
            saved.record?.confirmed?.modelSettings?.get(GPT)?.effort,
        )
    }

    @Test
    fun removedQueuedChoiceCannotReviveOrDiscardAnEarlierReceipt() = withDefaultModel { api, _ ->
        val initial = api.service.userModels()
        var catalog = initial
        val held = SuspendGate()
        val writes = mutableListOf<DefaultModelPreferenceUpdate>()
        val service =
            api.service
                .onModels { catalog }
                .onUpdate {
                    writes += it
                    held.hold()
                    api.service.updateDefaultModelPreference { it }
                }
        val store = temporary.modelStore(backgroundScope)
        val m = model(api, store, service = service)
        val _ = m.openWithModels()
        completeOnExit(held.release) {
            m.fast(true)
            held.started.await()
            m.select(CLAUDE)
            catalog = initial.copy(models = emptyList())
            runStep { m.invalidateRealtime(true) }
            assertNull(m.ui.pending)
            assertEquals(Notice.SaveRolledBack, m.ui.saveFeedback?.value)
            catalog = initial
            runStep { m.invalidateRealtime(true) }
        }
        val confirmed = m.await { it.record?.confirmed?.serviceTier != null }
        assertEquals(listOf(DefaultModelPreferenceUpdate(GPT, ModelServiceTier.PRIORITY)), writes)
        assertEquals(Notice.SaveRolledBack, confirmed.saveFeedback?.value)
        assertEquals(ModelServiceTier.PRIORITY, store.load(api.identity).confirmed.serviceTier)
    }

    @Test
    fun removedReselectionCannotReviveAfterTheIdenticalRequestFails() = withDefaultModel { api, _ ->
        val initial = api.service.userModels()
        var catalog = initial
        val held = SuspendGate()
        val writes = mutableListOf<DefaultModelPreferenceUpdate>()
        val service =
            api.service
                .onModels { catalog }
                .onUpdate {
                    writes += it
                    if (writes.size == 1) {
                        held.hold()
                        throw httpError(503)
                    }
                    api.service.updateDefaultModelPreference { it }
                }
        val m = model(api, service = service) { assertEquals(503, (it as ApiFailure.Http).status) }
        val _ = m.openWithModels()
        completeOnExit(held.release) {
            m.select(CLAUDE)
            held.started.await()
            m.select(GPT)
            m.select(CLAUDE)
            catalog = initial.copy(models = initial.models.filterNot { it.id == CLAUDE })
            runStep { m.invalidateRealtime(true) }
            assertNull(m.ui.pending)
            assertEquals(Notice.SaveRolledBack, m.ui.saveFeedback?.value)
            catalog = initial
            runStep { m.invalidateRealtime(true) }
        }
        runCurrent()
        assertEquals(listOf(claude), writes)
        assertEquals(GPT, m.ui.selectedModel)
    }

    @Test
    fun staleReceiptCannotFulfillASelectionRepeatedAfterANewerPreference() =
        withDefaultModel { api, fixture ->
            val held = SuspendGate()
            val service =
                api.service.onUpdate { update ->
                    val response = api.service.updateDefaultModelPreference { update }
                    if (fixture.writes.size == 1) held.hold()
                    response
                }
            val store = temporary.modelStore(backgroundScope)
            val m = model(api, store, service = service)
            val _ = m.openWithModels()
            completeOnExit(held.release) {
                fixture.updatedAt("2026-12-20T10:00:01Z")
                m.select(CLAUDE)
                held.started.await()
                fixture.selectAutoElsewhere()
                fixture.updatedAt("2026-12-20T10:00:02Z")
                m.invalidateRealtime(true)
                val _ = m.await { it.record?.confirmed?.selectedModel == "auto" }
                m.select(GPT)
                m.select(CLAUDE)
                fixture.updatedAt("2026-12-20T10:00:03Z")
            }
            val saved = m.awaitSettled()
            assertEquals(listOf(jp(CLAUDE), jp(CLAUDE)), fixture.writes.map { it["selectedModel"] })
            assertEquals(CLAUDE, saved.selectedModel)
            assertNull(saved.saveFeedback)
            assertEquals(CLAUDE, store.load(api.identity).confirmed.selectedModel)
        }

    @Test
    fun excludedInFlightChoiceCanStillConfirmBeforeNewerAutoSelection() =
        withDefaultModel { api, _ ->
            val initial = api.service.userModels()
            var catalog = initial
            val held = SuspendGate()
            val writes = mutableListOf<DefaultModelPreferenceUpdate>()
            val service =
                api.service
                    .onModels { catalog }
                    .onUpdate {
                        writes += it
                        if (it.selectedModel == CLAUDE) held.hold()
                        api.service.updateDefaultModelPreference { it }
                    }
            val m = model(api, service = service)
            val _ = m.openWithModels()
            completeOnExit(held.release) {
                m.select(CLAUDE)
                held.started.await()
                catalog = initial.copy(models = emptyList())
                runStep { m.invalidateRealtime(true) }
                assertEquals(claude, m.ui.pending)
                assertNull(m.ui.saveFeedback)
                m.select(null)
            }
            val saved = m.awaitSettled()
            assertEquals(listOf(claude, DefaultModelPreferenceUpdate(null, null)), writes)
            assertEquals("auto", saved.selectedModel)
            assertNull(saved.saveFeedback)
        }
}

internal class DefaultModelSettingsTest : DefaultModelSettingsTestFixture() {
    @Test
    fun queuedChangesCoalesceAndReopeningRestoresOnlyConfirmedValues() =
        withDefaultModel { api, fixture ->
            val rejectWrites = AtomicBoolean(false)
            val failedWrite = gate()
            fixture.commands.interceptCommandPath(PREF_PATH, "PUT") {
                if (rejectWrites.get()) "{}".toJsonResponse(503) else null
            }
            val file = temporary.newFolder().resolve("default-model.preferences_pb")
            val process = SupervisorJob(backgroundScope.coroutineContext[Job])
            val storageScope = CoroutineScope(backgroundScope.coroutineContext + process)
            val owner = SupervisorJob(process)
            val scope = CoroutineScope(backgroundScope.coroutineContext + owner)
            val prefs = PreferenceDataStoreFactory.create(scope = storageScope) { file }
            val store = DefaultModelStore(prefs, storageScope)
            try {
                val m =
                    model(api, store, scope) {
                        assertEquals(503, (it as ApiFailure.Http).status)
                        failedWrite.complete(Unit)
                    }
                assertEquals(GPT, m.openWithModels().selected?.id)
                assertNull(store.load(api.identity).confirmed.serviceTier)
                m.select(CLAUDE)
                assertEquals(Effort.HIGH, m.ui.effort)
                m.select(GPT)
                m.effort(Effort.HIGH)
                assertEquals(Effort.HIGH, m.ui.effort)
                m.fast(true)
                assertTrue(fixture.writes.isEmpty())
                val synced = m.awaitSettled()
                assertTrue(synced.fast)
                assertEquals(Effort.HIGH, synced.effort)
                val update = fixture.writes.single()
                assertEquals(jp("priority"), update["serviceTier"])
                assertEquals(jp("high"), update["modelSettingsPatch"]?.jsonObject?.get("effort"))
                assertFalse(update.containsKey("selectedImageModel"))
                rejectWrites.set(true)
                m.select(CLAUDE)
                runStep { failedWrite.await() }
                assertEquals(GPT, m.ui.selectedModel)
                assertNull(m.ui.pending)
                owner.cancelAndJoin()
                assertEquals("GPT 5.6 Sol", store.load(api.identity).confirmedLabel)
                val key =
                    stringPreferencesKey(
                        "${api.identity.workspaceStorageKey()}-${api.identity.authorizationScope}",
                    )
                prefs.edit { values ->
                    val record = Json.parseToJsonElement(checkNotNull(values[key])).jsonObject
                    assertFalse("edit" in record)
                    val oldEdit =
                        jsonObj(
                            "request" to
                                jsonObj("selectedModel" to jp(CLAUDE), "serviceTier" to JsonNull),
                            "failedAttempts" to JsonPrimitive(1),
                            "lastFailureMillis" to JsonPrimitive(currentTime),
                        )
                    values[key] =
                        JsonObject(
                                record - "confirmedLabel" +
                                    mapOf("edit" to oldEdit, "label" to jp("Claude Sonnet 5")),
                            )
                            .toString()
                }
            } finally {
                process.cancelAndJoin()
            }
            rejectWrites.set(false)
            val preferences = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
            val reopened = DefaultModelStore(preferences, backgroundScope)
            assertNull(
                reopened.load(api.identity.copy(workspaceId = "other")).confirmed.selectedModel,
            )
            assertNull(reopened.load(api.identity.copy(userId = "other")).confirmed.selectedModel)
            val actual =
                reopened
                    .load(api.identity.copy(authorizationScope = "other-scope"))
                    .confirmed
                    .selectedModel
            assertNull(actual)
            val m = model(api, reopened, identity = api.identity.copy(sessionId = "renewed"))
            val restored = m.await { it.record != null }
            assertEquals(GPT, restored.selectedModel)
            assertAllNull(restored.record?.confirmedLabel, restored.pending)
            m.openOverview()
            val cached = m.await { it.options != null }
            assertEquals(GPT, cached.selected?.id)
            assertEquals(Effort.HIGH, cached.effort)
            assertTrue(cached.fast)
            advanceTimeBy(30_000)
            assertEquals(1, fixture.writes.size)
            assertEquals(GPT, m.ui.selected?.id)
            m.showSettings(null)
            val refreshAt = checkNotNull(cached.record?.lastRefreshMillis) + 600_000
            advanceTimeBy((refreshAt - currentTime).coerceAtLeast(0))
            val refreshed = m.await { it.record?.lastRefreshMillis == refreshAt }
            assertEquals(GPT, refreshed.selected?.id)
            assertTrue(refreshed.fast)
            assertEquals(1, fixture.writes.size)
            assertEquals(
                jp("high"),
                fixture.preference["modelSettings"]
                    ?.jsonObject
                    ?.get(CLAUDE)
                    ?.jsonObject
                    ?.get("effort"),
            )
            m.showSettings(Dest.Overview)
            m.select(CLAUDE)
            val switched = m.awaitSettled()
            assertEquals(Effort.HIGH, switched.effort)
            assertFalse(switched.fast)
            assertEquals(JsonNull, fixture.writes.last()["serviceTier"])
        }

    @Test
    fun saveConfirmsItsFieldsAndKeepsAnotherModelsConfirmedEffort() =
        withDefaultModel { api, fixture ->
            val m = model(api)
            assertEquals(Effort.MEDIUM, m.openWithModels().effort)
            fixture.setModelEffort(CLAUDE, "medium")
            m.effort(Effort.HIGH)
            assertEquals(Effort.HIGH, m.awaitSettled().effort)
            assertEquals(
                jp(GPT),
                fixture.writes.single()["modelSettingsPatch"]?.jsonObject?.get("model"),
            )
            m.select(CLAUDE)
            assertEquals(Effort.HIGH, m.ui.effort)
        }

    @Test
    fun coldCatalogRetryConfirmsTheDefaultOnRecovery() = withDefaultModel { api, fixture ->
        val reads = AtomicInteger()
        fixture.commands.interceptCommandPath(MODELS_PATH, "GET") {
            if (reads.incrementAndGet() == 1) "{}".toJsonResponse(503) else null
        }
        val m = model(api) { assertEquals(503, (it as ApiFailure.Http).status) }
        m.openOverview()
        val recovered = m.await { it.options != null }
        assertFalse(recovered.catalogUnavailable)
        assertEquals(GPT, recovered.selected?.id)
        assertEquals(2, reads.get())
    }

    @Test
    fun ambiguousAutoSaveRollsBackUntilNormalSync() = withDefaultModel { api, fixture ->
        val save = fixture.commands.commandResponse
        fixture.commands.interceptCommandPath(PREF_PATH, "PUT") { request ->
            val response = save(request)
            if (fixture.writes.size == 1) "{}".toJsonResponse(503) else response
        }
        val m = model(api) { assertEquals(503, (it as ApiFailure.Http).status) }
        assertEquals(GPT, m.openWithModels().selected?.id)
        m.select(null)
        val confirmed = m.awaitSettled()
        assertEquals(GPT, confirmed.selectedModel)
        assertEquals(Notice.SaveRolledBack, confirmed.saveFeedback?.value)
        m.showSettings(null)
        advanceTimeBy(600_000)
        val _ = m.await { it.selectedModel == "auto" }
        assertEquals(JsonNull, fixture.writes.single()["selectedModel"])
    }

    @Test
    fun anExplicitNewChoiceFollowsAnAmbiguousWriteWithoutReadingBack() =
        withDefaultModel { api, fixture ->
            val requestGate = SuspendGate()
            val writes = mutableListOf<Pair<String?, String?>>()
            val reads = mutableListOf<Long>()
            val remote =
                api.service
                    .onModels {
                        reads += currentTime
                        api.service.userModels()
                    }
                    .onUpdate { update ->
                        writes += update.selectedModel to update.serviceTier?.name
                        if (update.serviceTier != null) {
                            requestGate.hold()
                            val _ = api.service.updateDefaultModelPreference { update }
                            throw httpError(503, retryAfter = 1L)
                        }
                        api.service.updateDefaultModelPreference { update }
                    }
            val m = model(api, service = remote, onFailure = {})
            val _ = m.openWithModels()
            m.fast(true)
            requestGate.started.await()
            m.select(CLAUDE)
            assertEquals(CLAUDE, m.ui.selected?.id)
            requestGate.release.complete(Unit)
            val confirmed = m.awaitSettled()
            assertNull(confirmed.saveFeedback)
            assertEquals(listOf(0L), reads)
            assertEquals(listOf(GPT to "PRIORITY", CLAUDE to null), writes)
            assertEquals(CLAUDE, confirmed.selected?.id)
            assertEquals(jp(CLAUDE), fixture.preference["selectedModel"])
            assertEquals(2, fixture.writes.size)
        }

    @Test
    fun restoredEffortTracksTheMemberExecutionRouteWithoutOverwritingTheSavedChoice() =
        withDefaultModel { api, fixture ->
            fixture.setModelEffort(GPT, "ultra")
            val m = model(api)
            val limited = m.openWithModels()
            assertEquals(Effort.MEDIUM, limited.effort)
            assertFalse(Effort.ULTRA in checkNotNull(limited.selected).efforts)
            m.effort(Effort.ULTRA)
            assertNull(m.ui.pending)
            m.showSettings(Dest.ModelAccounts)
            fixture.gptUltraAvailable = true
            m.showSettings(Dest.Overview)
            val hasUltra =
                Effort.ULTRA in checkNotNull(m.await { it.effort == Effort.ULTRA }.selected).efforts
            assertAllTrue(hasUltra, fixture.writes.isEmpty())
        }

    @Test
    fun failedFollowUpEffortAfterRoundTripRollsBackWithoutPersistingUnconfirmed() =
        withDefaultModel { api, fixture ->
            fixture.setModelEffort(GPT, "medium")
            val highGate = SuspendGate()
            val remote =
                api.service.onUpdate { update ->
                    when (update.modelSettingsPatch) {
                        ModelSettingsPatch(GPT, Effort.HIGH) -> highGate.hold()
                        ModelSettingsPatch(GPT, Effort.MEDIUM) -> throw httpError(400)
                        else -> Unit
                    }
                    api.service.updateDefaultModelPreference { update }
                }
            val store = temporary.modelStore(backgroundScope)
            val m = model(api, store, service = remote, onFailure = {})
            val _ = m.openWithModels()

            completeOnExit(highGate.release) {
                m.effort(Effort.HIGH)
                highGate.started.await()
                assertEquals(
                    Effort.MEDIUM,
                    store.load(api.identity).confirmed.modelSettings[GPT]?.effort,
                )
                m.effort(Effort.MEDIUM)
                m.select(CLAUDE)
                m.select(GPT)
                assertEquals(Effort.MEDIUM, m.ui.effort)
                assertEquals(
                    Effort.MEDIUM,
                    store.load(api.identity).confirmed.modelSettings[GPT]?.effort,
                )
            }

            val rolledBack = m.awaitSettled()
            assertEquals(Notice.SaveRolledBack, rolledBack.saveFeedback?.value)
            assertEquals(GPT, rolledBack.selected?.id)
            assertEquals(Effort.HIGH, rolledBack.effort)
            assertEquals(
                Effort.HIGH,
                store.load(api.identity).confirmed.modelSettings[GPT]?.effort,
            )

            m.select(CLAUDE)
            val _ = m.awaitSettled()
            m.select(GPT)
            val reopened = m.awaitSettled()
            assertEquals(Effort.HIGH, reopened.effort)
            assertNull(reopened.saveFeedback)
        }
}

internal class DefaultModelAccountRefreshTest : DefaultModelSettingsTestFixture() {
    @Test
    fun lateCacheRestoreDoesNotRetryADeniedChatRead() = withDefaultModel { api, _ ->
        val catalog = api.service.userModels()
        val file = temporary.newFolder().resolve("default-model.preferences_pb")
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
        val restoreGate = SuspendGate()
        val delayed =
            object : DataStore<Preferences> by prefs {
                override val data = prefs.data.onEach { restoreGate.hold() }
            }
        var reads = 0
        val service =
            api.service.onModels {
                if (++reads == 1) throw httpError(403)
                catalog
            }
        val m =
            model(api, DefaultModelStore(delayed, backgroundScope), service = service) {
                assertEquals(403, (it as ApiFailure.Http).status)
            }
        restoreGate.started.await()
        m.showSettings(null)
        m.showConversation(true)
        runStep { m.foreground(true) }
        assertTrue(m.ui.catalogUnavailable)

        restoreGate.release.complete(Unit)
        expectAfter(599_999) { assertAllNull(m.ui.record, m.ui.options) }
        assertEquals(1, reads)

        expectAfter(1) { assertEquals(2, reads) }
        assertEquals(GPT, m.ui.selectedModel)
    }

    @Test
    fun chatVisibilityBeforeAccountPageExitDoesNotDuplicateTheFirstRead() =
        withDefaultModel { api, _ ->
            val catalog = api.service.userModels()
            var reads = 0
            val m = model(api, service = api.service.onModels { catalog.also { reads++ } })
            m.showSettings(Dest.ModelAccounts)
            m.foreground(true)
            runStep { m.showConversation(true) }
            runStep { m.showSettings(null) }
            assertEquals(GPT, m.ui.selected?.id)
            assertEquals(1, reads)
        }

    @Test
    fun returnFromAccountsRefreshesAChoiceSavedOnFirstVisit() = withDefaultModel { api, fixture ->
        val store = temporary.modelStore(backgroundScope)
        val m = model(api, store)
        fixture.selectAutoElsewhere()
        assertEquals("auto", m.openWithModels().selectedModel)
        m.select(GPT)
        assertEquals(GPT, m.awaitSettled().selectedModel)
        assertEquals(1, fixture.writes.size)

        m.showSettings(Dest.ModelAccounts)
        fixture.onlyAuto = true
        fixture.selectAutoElsewhere()
        m.showSettings(Dest.Overview)
        val refreshed = m.await { it.options?.choices?.isEmpty() == true }
        assertEquals("auto", refreshed.selectedModel)
        assertEquals("auto", store.load(api.identity).confirmed.selectedModel)
    }

    @Test
    fun anOlderCatalogCannotOverwriteANewerConfirmedSave() = withDefaultModel { api, fixture ->
        fixture.updatedAt("2026-12-20T10:00:00Z")
        val requestGate = SuspendGate()
        var hold = false
        val remote =
            api.service.onModels {
                val response = api.service.userModels()
                if (hold) requestGate.hold()
                response
            }
        val store = temporary.modelStore(backgroundScope)
        val m = model(api, store, service = remote)
        assertEquals(GPT, m.openWithModels().selectedModel)
        m.showSettings(Dest.ModelAccounts)
        hold = true
        fixture.gptFastAvailable = false
        m.showSettings(Dest.Overview)
        requestGate.started.await()
        fixture.updatedAt("2026-12-20T10:00:01Z")
        m.select(CLAUDE)
        assertEquals(CLAUDE, m.awaitSettled().selectedModel)
        requestGate.release.complete(Unit)
        val refreshed = m.await {
            it.options?.choices?.any { it.id == GPT && !it.supportsFast } == true
        }
        assertEquals(CLAUDE, refreshed.selectedModel)
        assertEquals(CLAUDE, store.load(api.identity).confirmed.selectedModel)
    }
}

internal class DefaultModelAccessTest : DefaultModelSettingsTestFixture() {
    @Test
    fun save403EvictsThePersistedRecordAndRetiresAnOverlappingRead() = withDefaultModel { api, _ ->
        val store = temporary.modelStore(backgroundScope)
        val gate = SuspendGate()
        val catalog = api.service.userModels()
        var hold = false
        val service =
            api.service
                .onModels {
                    if (hold) withContext(NonCancellable) { gate.hold() }
                    catalog
                }
                .onUpdate { throw httpError(403) }
        val m = model(api, store, service = service, onFailure = {})
        assertEquals(GPT, m.openWithModels().selectedModel)
        assertEquals(GPT, store.load(api.identity).confirmed.selectedModel)
        completeOnExit(gate.release) {
            hold = true
            m.invalidateRealtime()
            gate.started.await()
            runStep { m.select(CLAUDE) }
            assertTrue(m.ui.catalogUnavailable)
            assertAllNull(m.ui.pending, m.ui.options, m.ui.record)
        }
        runCurrent()
        assertAllNull(m.ui.options, m.ui.record)
        assertNull(store.load(api.identity).confirmed.selectedModel)
    }

    @Test
    fun read403EvictsConfirmedRecordAndRetiresAnOverlappingSave() = withDefaultModel { api, _ ->
        val store = temporary.modelStore(backgroundScope)
        val started = gate()
        val release = gate()
        var failRead = false
        val service =
            api.service
                .onModels { if (failRead) throw httpError(403) else api.service.userModels() }
                .onUpdate { update ->
                    started.complete(Unit)
                    withContext(NonCancellable) {
                        release.await()
                        DefaultModelPreference(update.selectedModel, null, emptyMap())
                    }
                }
        val m = model(api, store = store, service = service, onFailure = {})
        assertEquals(GPT, m.openWithModels().selectedModel)
        assertEquals(GPT, store.load(api.identity).confirmed.selectedModel)

        m.select(CLAUDE)
        started.await()
        failRead = true
        m.foreground(false)
        m.foreground(true)
        val evicted = m.await { it.catalogUnavailable && it.record == null }
        runStep { release.complete(Unit) }
        assertAllNull(evicted.options, evicted.settingsCatalogRefreshFailure, m.ui.pending)
        assertAllNull(m.ui.record, m.ui.settingsCatalogRefreshFailure)
        assertNull(store.load(api.identity).confirmed.selectedModel)
    }
}
