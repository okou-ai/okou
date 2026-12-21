@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.jsonResponse
import ai.okou.android.settings.DefaultModelNotice as Notice
import ai.okou.android.settings.ModelEffort as Effort
import ai.okou.android.settings.ModelProvider as Provider
import ai.okou.android.state.SettingsDestination as Dest
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import java.net.NoRouteToHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val MODELS_PATH = "/api/v2/models"
private const val PREF_PATH = "/api/user-model-preference"
private const val GPT = "gpt-test"
private const val CLAUDE = "claude-test"

private val DefaultModelSettings.ui
    get() = state.value

private fun gate() = CompletableDeferred<Unit>()

private fun http(code: Int, retryAfter: Long? = null) =
    ApiFailure.Http(code, null, null, retryAfter)

private fun jsonObj(vararg pairs: Pair<String, JsonElement>) = JsonObject(pairs.toMap())

private fun jp(value: String) = JsonPrimitive(value)

private fun withDefaultModel(
    block: suspend TestScope.(ChatListApiFixture, DefaultModelApiFixture) -> Unit,
) = runTest { ChatListApiFixture().use { api -> block(api, DefaultModelApiFixture(api)) } }

private fun TestScope.advance(ms: Long) {
    advanceTimeBy(ms)
    runCurrent()
}

private fun TemporaryFolder.modelStore(scope: CoroutineScope) =
    DefaultModelStore(
        PreferenceDataStoreFactory.create(scope = scope) {
            newFolder().resolve("default-model.preferences_pb")
        },
        scope,
    )

private fun ChatListApiFixture.onCommand(
    handle: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
) {
    val prev = commandResponse
    commandResponse = { handle(it, prev) }
}

private fun ChatListApiFixture.failWrites(
    status: Int,
    after: Boolean = false,
    whenWrite: () -> Boolean,
) = onCommand { req, prev ->
    val isPut = req.method == "PUT" && req.requestUrl?.encodedPath == PREF_PATH
    if (after) {
        val res = prev(req)
        if (isPut && whenWrite()) jsonResponse("{}").setResponseCode(status) else res
    } else if (isPut && whenWrite()) jsonResponse("{}").setResponseCode(status) else prev(req)
}

private fun DefaultModelApiFixture.setModelEffort(model: String, effort: String) {
    preference =
        JsonObject(
            preference + ("modelSettings" to jsonObj(model to jsonObj("effort" to jp(effort)))),
        )
}

private fun DefaultModelApiFixture.updatedAt(time: String) {
    preference = JsonObject(preference + ("updatedAt" to jp(time)))
}

private fun WorkspaceSession.onModels(fn: suspend () -> UserModelCatalog) =
    object : WorkspaceSession by this {
        override suspend fun userModels() = fn()
    }

private fun WorkspaceSession.onUpdate(
    fn: suspend (DefaultModelPreferenceUpdate) -> DefaultModelPreference,
) =
    object : WorkspaceSession by this {
        override suspend fun updateDefaultModelPreference(update: DefaultModelPreferenceUpdate) =
            fn(update)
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

private suspend fun DefaultModelSettings.assertStandardCleared(
    store: DefaultModelStore,
    identity: WorkspaceIdentity,
) {
    assertFalse(ui.fast)
    assertNull(ui.pending)
    assertNull(store.load(identity).confirmed.serviceTier)
}

internal abstract class DefaultModelSettingsTestFixture {
    @get:Rule val temporary = TemporaryFolder()

    protected fun TestScope.model(
        api: ChatListApiFixture,
        store: DefaultModelStore = temporary.modelStore(backgroundScope),
        scope: CoroutineScope = backgroundScope,
        identity: WorkspaceIdentity = api.identity,
        service: WorkspaceSession = api.service,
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

internal class DefaultModelSettingsTest : DefaultModelSettingsTestFixture() {
    private val DefaultModelSettings.notices
        get() = state.mapNotNull { it.saveFeedback }.distinctUntilChanged().mapNotNull { it.value }

    @Test
    fun conversationLoadsDisplayNamesWithoutOpeningTheModelPickerAndReusesItsRead() =
        withDefaultModel { api, _ ->
            val release = gate()
            var reads = 0
            val m =
                model(
                    api,
                    service =
                        api.service.onModels {
                            reads++
                            release.await()
                            api.service.userModels()
                        },
                )
            m.foreground(true)
            m.showConversation(true)
            runCurrent()
            val started = checkNotNull(m.ui.catalogReadStartedAt)
            m.showComposerOptions(true)
            m.showComposerOptions(false)
            assertSame(started, m.ui.catalogReadStartedAt)
            release.complete(Unit)
            val loaded = m.await { it.options != null }
            assertEquals("GPT 5.6 Sol", loaded.options?.choices?.first { it.id == GPT }?.label)
            m.showConversation(false)
            m.showConversation(true)
            runCurrent()
            assertEquals(1, reads)
            assertNull(m.ui.catalogReadStartedAt)
            assertEquals(loaded.options, m.ui.options)
        }

    @Test
    fun openingComposerOptionsRecoversFromAFailedConversationCatalogRead() =
        withDefaultModel { api, _ ->
            val catalog = api.service.userModels()
            var reads = 0
            val m =
                model(
                    api,
                    service =
                        api.service.onModels { if (++reads <= 3) throw http(503) else catalog },
                    onFailure = {},
                )
            m.foreground(true)
            m.showConversation(true)
            advance(6_000)
            assertTrue(m.ui.catalogUnavailable)
            assertEquals(3, reads)
            m.showComposerOptions(true)
            runCurrent()
            assertFalse(m.ui.catalogUnavailable)
            assertEquals("GPT 5.6 Sol", m.ui.options?.choices?.first { it.id == GPT }?.label)
            m.showComposerOptions(false)
            m.showComposerOptions(true)
            runCurrent()
            assertEquals(5, reads)
        }

    @Test
    fun coldSettingsConfirmsTheDefaultAndChoicesTogether() = withDefaultModel { api, fixture ->
        val reads = AtomicInteger()
        api.onCommand { req, prev ->
            if (req.requestUrl?.encodedPath == MODELS_PATH) reads.incrementAndGet()
            prev(req)
        }
        val releaseCatalog = gate()
        val m =
            model(
                api,
                service =
                    api.service.onModels {
                        releaseCatalog.await()
                        api.service.userModels()
                    },
            )
        m.openOverview()
        runCurrent()
        assertFalse(m.ui.confirmedSelectionKnown)
        val startedAt = checkNotNull(m.ui.catalogReadStartedAt)
        m.showComposerOptions(true)
        m.showSettings(Dest.ModelAccounts)
        assertSame(startedAt, m.ui.catalogReadStartedAt)
        m.showComposerOptions(false)
        assertNull(m.ui.catalogReadStartedAt)
        m.showSettings(Dest.Overview)
        runCurrent()
        assertNotSame(startedAt, checkNotNull(m.ui.catalogReadStartedAt))
        releaseCatalog.complete(Unit)
        val loaded = m.await { it.options != null && it.record != null }
        assertNull(loaded.catalogReadStartedAt)
        assertEquals(GPT, loaded.selected?.id)
        assertEquals(Effort.MEDIUM, loaded.effort)
        assertTrue(loaded.confirmedSelectionKnown)
        assertEquals(1, reads.get())
        m.showSettings(Dest.Instructions)
        m.showSettings(Dest.ModelAccounts)
        m.showSettings(Dest.Account)
        advanceTimeBy(600_001)
        assertEquals(1, reads.get())
        m.showSettings(null)
        val refreshed = m.await { it.record?.lastRefreshMillis != loaded.record?.lastRefreshMillis }
        assertEquals(GPT, refreshed.selected?.id)
        assertEquals(2, reads.get())
        assertTrue(fixture.writes.isEmpty())
    }

    @Test
    fun openingSettingsDiscardsAnEarlierReadAndForegroundCatchesUpOnSchedule() =
        withDefaultModel { api, _ ->
            val old = api.service.userModels()
            val entered = gate()
            val release = gate()
            val attempts = mutableListOf<Long>()
            val remote =
                api.service.onModels {
                    attempts += currentTime
                    if (attempts.size == 1) {
                        entered.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                        old
                    } else old.copy(preference = old.preference.copy(selectedModel = CLAUDE))
                }
            val m = model(api, service = remote)
            m.showSettings(null)
            m.foreground(true)
            entered.await()
            m.showSettings(Dest.CreditBalance)
            release.complete(Unit)
            runCurrent()
            assertNull(m.ui.selectedModel)
            assertNull(m.ui.record?.lastRefreshMillis)
            assertEquals(listOf(0L), attempts)
            m.showSettings(null)
            runCurrent()
            assertEquals(CLAUDE, m.ui.selectedModel)
            assertEquals(listOf(0L, 0L), attempts)
            advance(599_999)
            assertEquals(2, attempts.size)
            advance(1)
            assertEquals(600_000L, attempts.last())
            m.foreground(false)
            advanceTimeBy(600_000)
            assertEquals(3, attempts.size)
            m.foreground(true)
            runCurrent()
            assertEquals(listOf(0L, 0L, 600_000L, 1_200_000L), attempts)
        }

    @Test
    fun queuedChangesCoalesceAndReopeningRestoresOnlyConfirmedValues() =
        withDefaultModel { api, fixture ->
            val rejectWrites = AtomicBoolean(false)
            val failedWrite = gate()
            api.failWrites(503) { rejectWrites.get() }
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
                failedWrite.await()
                runCurrent()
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
            val reopened =
                DefaultModelStore(
                    PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                    backgroundScope,
                )
            assertNull(
                reopened.load(api.identity.copy(workspaceId = "other")).confirmed.selectedModel,
            )
            assertNull(reopened.load(api.identity.copy(userId = "other")).confirmed.selectedModel)
            assertNull(
                reopened
                    .load(api.identity.copy(authorizationScope = "other-scope"))
                    .confirmed
                    .selectedModel,
            )
            val m = model(api, reopened, identity = api.identity.copy(sessionId = "renewed"))
            val restored = m.await { it.record != null }
            assertEquals(GPT, restored.selectedModel)
            assertNull(restored.record?.confirmedLabel)
            assertNull(restored.pending)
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
    fun coldCatalogRetryConfirmsTheDefaultOnRecovery() = withDefaultModel { api, _ ->
        val reads = AtomicInteger()
        api.onCommand { req, prev ->
            if (req.requestUrl?.encodedPath == MODELS_PATH && reads.incrementAndGet() == 1)
                jsonResponse("{}").setResponseCode(503)
            else prev(req)
        }
        val m = model(api) { assertEquals(503, (it as ApiFailure.Http).status) }
        m.openOverview()
        val recovered = m.await { it.options != null }
        assertFalse(recovered.catalogUnavailable)
        assertEquals(GPT, recovered.selected?.id)
        assertEquals(2, reads.get())
    }

    @Test
    fun cachedCatalogKeepsItsOptionsAfterThreeAttemptsAndRecoversOnForegrounding() =
        withDefaultModel { api, _ ->
            val userModels = api.service.userModels()
            var unavailable = false
            val attempts = mutableListOf<Long>()
            val remote =
                api.service.onModels {
                    if (unavailable) {
                        attempts += currentTime
                        throw http(503)
                    } else userModels
                }
            val m = model(api, service = remote, onFailure = {})
            assertEquals(GPT, m.openWithModels().selected?.id)
            m.showSettings(Dest.ModelAccounts)
            unavailable = true
            val started = currentTime
            m.showSettings(Dest.Overview)
            advanceTimeBy(6_000)
            assertEquals(listOf(started, started + 3_000), attempts)
            assertFalse(m.ui.catalogUnavailable)
            runCurrent()
            assertEquals(listOf(started, started + 3_000, started + 6_000), attempts)
            assertTrue(m.ui.catalogUnavailable)
            assertNotNull(m.ui.settingsCatalogRefreshFailure)
            assertEquals(GPT, m.ui.selected?.id)
            advanceTimeBy(60_000)
            assertEquals(3, attempts.size)
            m.showSettings(Dest.ModelAccounts)
            assertNull(m.ui.settingsCatalogRefreshFailure)
            m.foreground(false)
            unavailable = false
            m.openOverview()
            runCurrent()
            assertFalse(m.ui.catalogUnavailable)
            assertNull(m.ui.settingsCatalogRefreshFailure)
            assertEquals(GPT, m.ui.selected?.id)
        }

    @Test
    fun anOlderWriteCannotReplaceTheLatestLocalChoice() = withDefaultModel { api, fixture ->
        val first = gate()
        val last = gate()
        val releaseFirst = gate()
        val releaseLast = gate()
        val remote =
            api.service.onUpdate { update ->
                if (update.selectedModel == GPT) {
                    first.complete(Unit)
                    releaseFirst.await()
                } else {
                    last.complete(Unit)
                    releaseLast.await()
                }
                api.service.updateDefaultModelPreference(update)
            }
        val m = model(api, service = remote)
        val _ = m.openWithModels()
        m.fast(true)
        first.await()
        m.select(CLAUDE)
        m.select(null)
        assertNull(m.ui.selected)
        releaseFirst.complete(Unit)
        last.await()
        assertEquals(GPT, m.ui.record?.confirmed?.selectedModel)
        assertNull(m.ui.selected)
        assertFalse(m.ui.fast)
        releaseLast.complete(Unit)
        val _ = m.awaitSettled()
        assertEquals("auto", m.ui.selectedModel)
        assertEquals(listOf(jp(GPT), JsonNull), fixture.writes.map { it["selectedModel"] })
    }

    @Test
    fun ambiguousAutoSaveRollsBackUntilNormalSync() = withDefaultModel { api, fixture ->
        api.failWrites(503, after = true) { fixture.writes.size == 1 }
        val m = model(api) { assertEquals(503, (it as ApiFailure.Http).status) }
        assertEquals(GPT, m.openWithModels().selected?.id)
        m.select(null)
        val confirmed = m.awaitSettled()
        assertEquals(GPT, confirmed.selectedModel)
        assertEquals(Notice.SaveRolledBack, confirmed.saveFeedback?.value)
        m.showSettings(null)
        advanceTimeBy(600_000)
        val _ = m.await { it.selectedModel == "auto" }
        assertEquals(1, fixture.writes.size)
        assertEquals(JsonNull, fixture.writes.single()["selectedModel"])
    }

    @Test
    fun anExplicitNewChoiceFollowsAnAmbiguousWriteWithoutReadingBack() =
        withDefaultModel { api, fixture ->
            val started = gate()
            val fail = gate()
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
                            started.complete(Unit)
                            fail.await()
                            val _ = api.service.updateDefaultModelPreference(update)
                            throw http(503, 1L)
                        }
                        api.service.updateDefaultModelPreference(update)
                    }
            val m = model(api, service = remote, onFailure = {})
            val _ = m.openWithModels()
            m.fast(true)
            started.await()
            m.select(CLAUDE)
            assertEquals(CLAUDE, m.ui.selected?.id)
            fail.complete(Unit)
            val confirmed = m.awaitSettled()
            assertNull(confirmed.saveFeedback)
            assertEquals(listOf(0L), reads)
            assertEquals(listOf(GPT to "PRIORITY", CLAUDE to null), writes)
            assertEquals(CLAUDE, confirmed.selected?.id)
            assertEquals(jp(CLAUDE), fixture.preference["selectedModel"])
            assertEquals(2, fixture.writes.size)
        }

    @Test
    fun safeSaveRetriesFinishBeforeTheScheduledRead() = withDefaultModel { api, _ ->
        val userModels = api.service.userModels()
        val writes = mutableListOf<Long>()
        val reads = mutableListOf<Long>()
        val remote =
            api.service
                .onModels {
                    reads += currentTime
                    userModels
                }
                .onUpdate {
                    writes += currentTime
                    throw ApiFailure.Network(NoRouteToHostException())
                }
        val store = temporary.modelStore(backgroundScope)
        val m = model(api, store, service = remote, onFailure = {})
        val notices = mutableListOf<Notice>()
        backgroundScope.launch { m.notices.collect { notices += it } }
        val _ = m.openWithModels()
        m.fast(true)
        runCurrent()
        assertTrue(m.ui.fast)
        advanceTimeBy(1_000)
        advance(1_000)
        assertEquals(listOf(0L), writes)
        advance(1_000)
        assertEquals(listOf(0L, 3_000L), writes)
        advanceTimeBy(2_999)
        assertTrue(notices.isEmpty())
        advance(1)
        assertEquals(listOf(0L, 3_000L, 6_000L), writes)
        assertEquals(listOf(0L), reads)
        assertEquals(listOf(Notice.SaveRolledBack), notices)
        m.assertStandardCleared(store, api.identity)
        advance(30_000)
        assertEquals(listOf(0L, 3_000L, 6_000L), writes)
        assertEquals(listOf(Notice.SaveRolledBack), notices)
        m.showSettings(null)
        advance(600_000 - currentTime)
        assertEquals(600_000L, reads.last())
        m.assertStandardCleared(store, api.identity)
        m.showSettings(Dest.Overview)
        advanceTimeBy(599_000)
        m.fast(true)
        runCurrent()
        assertTrue(m.ui.fast)
        val attemptTimes = listOf(0L, 3_000L, 6_000L, 1_199_000L)
        assertEquals(attemptTimes, writes)
        m.showSettings(null)
        advance(1_000)
        assertEquals(600_000L, reads.last())
        assertTrue(m.ui.fast)
        assertEquals(attemptTimes, writes)
        advance(5_000)
        assertEquals(1_205_000L, reads.last())
        assertFalse(m.ui.fast)
        assertNull(store.load(api.identity).confirmed.serviceTier)
        advanceTimeBy(20_000)
        assertEquals(attemptTimes + listOf(1_202_000L, 1_205_000L), writes)
        assertEquals(List(2) { Notice.SaveRolledBack }, notices)
    }

    @Test
    fun aDefinitiveRejectionImmediatelyRestoresTheConfirmedValue() =
        withDefaultModel { api, fixture ->
            val writes = AtomicInteger()
            api.failWrites(400) {
                writes.incrementAndGet()
                true
            }
            val store = temporary.modelStore(backgroundScope)
            val m = model(api, store) { assertEquals(400, (it as ApiFailure.Http).status) }
            val _ = m.openWithModels()
            m.fast(true)
            assertTrue(m.ui.fast)
            assertEquals(Notice.SaveRolledBack, m.notices.first())
            assertFalse(m.ui.fast)
            assertNull(m.ui.pending)
            assertEquals(JsonNull, fixture.preference["serviceTier"])
            runCurrent()
            assertNull(store.load(api.identity).confirmed.serviceTier)
            m.foreground(false)
            advanceTimeBy(600_000)
            m.foreground(true)
            assertFalse(m.ui.fast)
            assertEquals(1, writes.get())
        }

    @Test
    fun anInvalidFastMultiplierKeepsASelectableModelOnStandard() =
        withDefaultModel { api, fixture ->
            fixture.gptFastMultiplier = 0.0
            val m = model(api)
            val state = m.openWithModels()
            assertEquals(GPT, state.selected?.id)
            assertNull(state.selected?.fastMultiplier)
            m.fast(true)
            assertFalse(m.ui.fast)
            assertTrue(fixture.writes.isEmpty())
            fixture.gptFastMultiplier = 2.75
            m.foreground(false)
            m.foreground(true)
            assertFalse(m.await { it.selected?.fastMultiplier == 2.75 }.fast)
            m.fast(true)
            assertTrue(m.awaitSettled().fast)
            assertEquals(jp("priority"), fixture.writes.single()["serviceTier"])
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
            assertTrue(
                Effort.ULTRA in
                    checkNotNull(m.await { it.effort == Effort.ULTRA }.selected).efforts,
            )
            assertTrue(fixture.writes.isEmpty())
        }

    @Test
    fun modelCatalogPropagatesEveryProviderIntoChoices() = runTest {
        ChatListApiFixture().use { api ->
            api.onCommand { req, prev ->
                if (req.requestUrl?.encodedPath == MODELS_PATH) {
                    jsonResponse(
                        """{"preference":{"selectedModel":"auto","serviceTier":null,"modelSettings":{},"selectedImageModel":null,"updatedAt":null},"models":[{"id":"auto","name":"Okou","shortName":"Okou","provider":"built-in"},{"id":"okou-pro","name":"Okou Pro","shortName":"Okou Pro","provider":"built-in"},{"id":"gpt-5","name":"GPT 5","shortName":"GPT 5","provider":"codex"},{"id":"claude-sonnet","name":"Claude Sonnet","shortName":"Claude Sonnet","provider":"claude"},{"id":"gemini-3","name":"Gemini 3","shortName":"Gemini 3","provider":"antigravity"}]}""",
                    )
                } else prev(req)
            }
            val m = model(api)
            m.openOverview()
            val choices = checkNotNull(m.await { it.options != null }.options).choices
            assertEquals(
                mapOf(
                    "okou-pro" to Provider.BUILT_IN,
                    "gpt-5" to Provider.CODEX,
                    "claude-sonnet" to Provider.CLAUDE,
                    "gemini-3" to Provider.ANTIGRAVITY,
                ),
                choices.associate { it.id to it.provider },
            )
        }
    }
}

internal class DefaultModelAccountRefreshTest : DefaultModelSettingsTestFixture() {
    @Test
    fun lateCacheRestoreDoesNotRetryADeniedChatRead() = withDefaultModel { api, _ ->
        val catalog = api.service.userModels()
        val file = temporary.newFolder().resolve("default-model.preferences_pb")
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
        val restoring = gate()
        val release = gate()
        val delayed =
            object : DataStore<Preferences> by prefs {
                override val data =
                    prefs.data.onEach {
                        restoring.complete(Unit)
                        release.await()
                    }
            }
        var reads = 0
        val service =
            api.service.onModels {
                if (++reads == 1) throw http(403)
                catalog
            }
        val m =
            model(api, DefaultModelStore(delayed, backgroundScope), service = service) {
                assertEquals(403, (it as ApiFailure.Http).status)
            }
        restoring.await()
        m.showSettings(null)
        m.showConversation(true)
        m.foreground(true)
        runCurrent()
        assertTrue(m.ui.catalogUnavailable)

        release.complete(Unit)
        advance(599_999)
        assertNull(m.ui.record)
        assertNull(m.ui.options)
        assertEquals(1, reads)

        advance(1)
        assertEquals(2, reads)
        assertEquals(GPT, m.ui.selectedModel)
    }

    @Test
    fun returningDirectlyToChatRefreshesBothModelsAndDefaultWithoutANotice() =
        withDefaultModel { api, fixture ->
            var catalog = api.service.userModels()
            fixture.onlyAuto = true
            fixture.selectAutoElsewhere()
            val disconnected = api.service.userModels()
            var reads = 0
            val service = api.service.onModels { catalog.also { reads++ } }
            val store = temporary.modelStore(backgroundScope)
            val m = model(api, store, service = service)
            m.showSettings(null)
            m.foreground(true)
            m.showConversation(true)
            assertEquals(GPT, m.await { it.options != null }.selected?.id)
            assertEquals(1, reads)

            m.showConversation(false)
            m.showSettings(Dest.ModelAccounts)
            m.foreground(false)
            catalog = disconnected
            m.foreground(true)
            m.showConversation(true)
            m.showSettings(null)
            runCurrent()

            assertEquals(2, reads)
            assertEquals("auto", m.ui.selectedModel)
            assertTrue(checkNotNull(m.ui.options).choices.isEmpty())
            assertEquals("auto", store.load(api.identity).confirmed.selectedModel)
            assertTrue(fixture.writes.isEmpty())
        }

    @Test
    fun chatVisibilityBeforeAccountPageExitDoesNotDuplicateTheFirstRead() =
        withDefaultModel { api, _ ->
            val catalog = api.service.userModels()
            var reads = 0
            val m = model(api, service = api.service.onModels { catalog.also { reads++ } })
            m.showSettings(Dest.ModelAccounts)
            m.foreground(true)
            m.showConversation(true)
            runCurrent()
            m.showSettings(null)
            runCurrent()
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
        val saved = m.awaitSettled()
        assertEquals(GPT, saved.selectedModel)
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
    fun aFailedReadCannotConsumeANewerAccountNotice() = withDefaultModel { api, fixture ->
        val connected = api.service.userModels()
        fixture.onlyAuto = true
        fixture.selectAutoElsewhere()
        val disconnected = api.service.userModels()
        val release = gate()
        var reads = 0
        val remote =
            api.service.onModels {
                when (++reads) {
                    1 -> connected
                    in 2..3 -> throw http(503)
                    4 -> {
                        release.await()
                        throw http(503)
                    }
                    else -> disconnected
                }
            }
        val m = model(api, service = remote, onFailure = {})
        m.showSettings(null)
        m.foreground(true)
        assertEquals(GPT, m.await { it.record?.lastRefreshMillis != null }.selectedModel)
        m.showSettings(Dest.Overview)
        advance(6_000)
        assertEquals(4, reads)
        repeat(3) { m.invalidateRealtime() }
        release.complete(Unit)
        runCurrent()
        assertEquals(5, reads)
        assertFalse(m.ui.catalogUnavailable)
        assertTrue(checkNotNull(m.ui.options).choices.isEmpty())
        assertEquals("auto", m.ui.selectedModel)
    }

    @Test
    fun reopenedCatalogUpdatesAPreviouslySyncedDefaultWithoutAnotherNotice() =
        withDefaultModel { api, fixture ->
            val store = temporary.modelStore(backgroundScope)
            store.save(
                api.identity,
                DefaultModelRecord(
                    api.service.userModels().preference,
                    lastRefreshMillis = currentTime,
                ),
            )
            fixture.onlyAuto = true
            fixture.selectAutoElsewhere()
            val reopened = model(api, store)
            assertEquals(GPT, reopened.await { it.record != null }.selectedModel)
            reopened.openOverview()
            val refreshed = reopened.await { it.options != null }
            assertTrue(checkNotNull(refreshed.options).choices.isEmpty())
            assertEquals("auto", refreshed.selectedModel)
            assertEquals("auto", store.load(api.identity).confirmed.selectedModel)
        }

    @Test
    fun aColdPageConfirmsTheDefaultBeforeTheSlowStartupReadReturns() =
        withDefaultModel { api, fixture ->
            val old = api.service.userModels()
            fixture.onlyAuto = true
            fixture.selectAutoElsewhere()
            val disconnected = api.service.userModels()
            val started = gate()
            val release = gate()
            var reads = 0
            val remote =
                api.service.onModels {
                    if (++reads == 1) {
                        started.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                        old
                    } else disconnected
                }
            val store = temporary.modelStore(backgroundScope)
            val m = model(api, store, service = remote)
            m.showSettings(null)
            m.foreground(true)
            try {
                started.await()
                assertFalse(m.ui.confirmedSelectionKnown)
                m.showConversation(true)
                m.showComposerOptions(true)
                runCurrent()
                assertEquals(2, reads)
                assertTrue(m.ui.confirmedSelectionKnown)
                assertEquals("auto", m.ui.selectedModel)
                assertTrue(checkNotNull(m.ui.options).choices.isEmpty())
                assertEquals("auto", store.load(api.identity).confirmed.selectedModel)
            } finally {
                release.complete(Unit)
            }
            runCurrent()
            assertEquals("auto", m.ui.selectedModel)
            assertTrue(checkNotNull(m.ui.options).choices.isEmpty())
            assertEquals("auto", store.load(api.identity).confirmed.selectedModel)
            assertTrue(fixture.writes.isEmpty())
        }

    @Test
    fun scheduledSyncSharesThePageReadWhenOnlyAnotherSubscriptionChanges() =
        withDefaultModel { api, fixture ->
            fixture.updatedAt("2026-12-20T10:00:00Z")
            val catalog = api.service.userModels()
            val connected =
                catalog.copy(preference = catalog.preference.copy(selectedModel = CLAUDE))
            val disconnected = connected.copy(models = connected.models.filterNot { it.id == GPT })
            val release = gate()
            var reads = 0
            val remote =
                api.service.onModels {
                    when (++reads) {
                        1 -> connected
                        else -> {
                            release.await()
                            disconnected
                        }
                    }
                }
            val store = temporary.modelStore(backgroundScope)
            val m = model(api, store, service = remote)
            m.showSettings(null)
            m.foreground(true)
            assertEquals(CLAUDE, m.await { it.options != null }.selected?.id)
            assertTrue(checkNotNull(m.ui.options).choices.any { it.id == GPT })
            m.showConversation(true)
            advance(599_000)
            assertEquals(1, reads)

            m.showComposerOptions(true)
            advance(1_000)
            assertEquals(2, reads)
            release.complete(Unit)
            runCurrent()
            assertEquals(CLAUDE, m.ui.selected?.id)
            assertEquals(listOf(CLAUDE), checkNotNull(m.ui.options).choices.map { it.id })
            assertEquals(CLAUDE, store.load(api.identity).confirmed.selectedModel)
            advance(599_999)
            assertEquals(2, reads)
            advance(1)
            assertEquals(3, reads)
        }

    @Test
    fun anOlderCatalogCannotOverwriteANewerConfirmedSave() = withDefaultModel { api, fixture ->
        fixture.updatedAt("2026-12-20T10:00:00Z")
        val started = gate()
        val release = gate()
        var hold = false
        val remote =
            api.service.onModels {
                val response = api.service.userModels()
                if (hold) {
                    started.complete(Unit)
                    release.await()
                }
                response
            }
        val store = temporary.modelStore(backgroundScope)
        val m = model(api, store, service = remote)
        assertEquals(GPT, m.openWithModels().selectedModel)
        m.showSettings(Dest.ModelAccounts)
        hold = true
        fixture.gptFastAvailable = false
        m.showSettings(Dest.Overview)
        started.await()
        fixture.updatedAt("2026-12-20T10:00:01Z")
        m.select(CLAUDE)
        assertEquals(CLAUDE, m.awaitSettled().selectedModel)
        release.complete(Unit)
        val refreshed = m.await {
            it.options?.choices?.any { choice ->
                choice.id == GPT && choice.fastMultiplier == null
            } == true
        }
        assertEquals(CLAUDE, refreshed.selectedModel)
        assertEquals(CLAUDE, store.load(api.identity).confirmed.selectedModel)
    }

    @Test
    fun lateSuccessfulSaveCannotUndoDisconnect() =
        checkDisconnectAfterSave(saveReturnsFirst = false)

    @Test
    fun disconnectDuringSaveWinsEvenWhenItsRefreshReturnsLast() =
        checkDisconnectAfterSave(saveReturnsFirst = true)

    private fun checkDisconnectAfterSave(saveReturnsFirst: Boolean) =
        withDefaultModel { api, fixture ->
            val committed = gate()
            val releaseSave = gate()
            val refreshing = gate()
            val releaseRefresh = gate()
            val remote =
                api.service
                    .onUpdate { update ->
                        val receipt = api.service.updateDefaultModelPreference(update)
                        committed.complete(Unit)
                        releaseSave.await()
                        receipt
                    }
                    .onModels {
                        val response = api.service.userModels()
                        if (fixture.onlyAuto) {
                            refreshing.complete(Unit)
                            releaseRefresh.await()
                        }
                        response
                    }
            val store = temporary.modelStore(backgroundScope)
            val m = model(api, store, service = remote)
            assertEquals(GPT, m.openWithModels().selectedModel)
            fixture.updatedAt("2026-12-20T10:00:00Z")
            m.effort(Effort.HIGH)
            committed.await()

            // The server repairs the selection after applying the edit, before its receipt arrives.
            fixture.onlyAuto = true
            fixture.selectAutoElsewhere()
            fixture.updatedAt("2026-12-20T10:00:01Z")
            m.invalidateRealtime()
            refreshing.await()
            if (saveReturnsFirst) {
                releaseSave.complete(Unit)
                runCurrent()
                assertNull(m.ui.pending)
                releaseRefresh.complete(Unit)
            } else {
                releaseRefresh.complete(Unit)
                runCurrent()
                assertEquals("auto", m.ui.record?.confirmed?.selectedModel)
                assertEquals(GPT, m.ui.selectedModel)
                releaseSave.complete(Unit)
            }
            runCurrent()
            assertNull(m.ui.pending)
            assertNull(m.ui.saveFeedback)
            assertTrue(checkNotNull(m.ui.options).choices.isEmpty())
            assertEquals("auto", m.ui.selectedModel)
            assertEquals("auto", store.load(api.identity).confirmed.selectedModel)
            assertEquals(1, fixture.writes.size)
        }

    @Test
    fun rejectedRetryRollsBackToTheSelectionConfirmedAfterDisconnect() =
        checkRetryAfterDisconnect(Dest.Overview)

    @Test
    fun rejectedRetryUsesTheDefaultRefreshedOnReturnFromAccounts() =
        checkRetryAfterDisconnect(Dest.ModelAccounts)

    private fun checkRetryAfterDisconnect(page: Dest) = withDefaultModel { api, fixture ->
        val connected = api.service.userModels()
        fixture.onlyAuto = true
        fixture.selectAutoElsewhere()
        val disconnected = api.service.userModels()
        var removed = false
        val service =
            api.service
                .onModels { if (removed) disconnected else connected }
                .onUpdate { throw http(if (removed) 400 else 429) }
        val store = temporary.modelStore(backgroundScope)
        val m = model(api, store, service = service, onFailure = {})
        assertEquals(GPT, m.openWithModels().selectedModel)
        m.effort(Effort.HIGH)
        runCurrent()

        // The subscription disappears during the rate-limit delay.
        m.showSettings(page)
        removed = true
        m.invalidateRealtime()
        runCurrent()
        m.showSettings(Dest.Overview)
        runCurrent()
        assertEquals(Effort.HIGH, m.ui.pending?.modelSettingsPatch?.effort)
        assertEquals(GPT, m.ui.selectedModel)
        assertEquals("auto", m.ui.record?.confirmed?.selectedModel)
        assertTrue(m.ui.options?.choices?.isEmpty() == true)

        advance(3_000)
        assertEquals(Notice.SaveRolledBack, m.ui.saveFeedback?.value)
        assertEquals("auto", m.ui.selectedModel)
        assertEquals("auto", store.load(api.identity).confirmed.selectedModel)
    }

    @Test
    fun queuedSaveClearsFastWhenTheSubscriptionRouteLosesIt() = withDefaultModel { api, fixture ->
        val started = gate()
        val release = gate()
        val service =
            api.service.onUpdate { update ->
                if (update.modelSettingsPatch?.effort == Effort.HIGH) {
                    started.complete(Unit)
                    release.await()
                }
                api.service.updateDefaultModelPreference(update)
            }
        val m = model(api, service = service)
        assertEquals(2.5, m.openWithModels().selected?.fastMultiplier)
        m.fast(true)
        assertTrue(m.awaitSettled().fast)
        m.effort(Effort.HIGH)
        started.await()
        m.effort(Effort.MEDIUM)
        assertTrue(m.ui.fast)
        fixture.gptFastAvailable = false
        m.foreground(false)
        m.foreground(true)
        assertFalse(m.await { it.selected?.fastMultiplier == null }.fast)
        release.complete(Unit)
        val confirmed = m.awaitSettled()
        assertEquals(Effort.MEDIUM, confirmed.effort)
        assertNull(confirmed.record?.confirmed?.serviceTier)
        assertEquals(
            listOf(jp("priority"), jp("priority"), JsonNull),
            fixture.writes.map { it["serviceTier"] },
        )
    }

    @Test
    fun read403EvictsConfirmedRecordAndRetiresAnOverlappingSave() = withDefaultModel { api, _ ->
        val store = temporary.modelStore(backgroundScope)
        val started = gate()
        val release = gate()
        var failRead = false
        val service =
            api.service
                .onModels { if (failRead) throw http(403) else api.service.userModels() }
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
        release.complete(Unit)
        runCurrent()
        assertNull(evicted.options)
        assertNull(m.ui.pending)
        assertNull(m.ui.record)
        assertNull(store.load(api.identity).confirmed.selectedModel)
    }
}
