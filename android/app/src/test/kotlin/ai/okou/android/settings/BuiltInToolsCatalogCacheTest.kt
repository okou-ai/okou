@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.HttpRejection
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.state.SettingsDestination as Dest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.*
import org.junit.Test

internal class BuiltInToolsCatalogCacheTest : WorkspaceSettingsModelTestFixture() {
    private val finance = listOf(DataToolFamily("finance", emptyMap()))

    private class Auth {
        var ok = true

        fun revoke() {
            ok = false
        }
    }

    private val BuiltInToolsSettings.cat
        get() = state.value.catalog

    private val DefaultModelSettings.ui
        get() = state.value

    private fun TestScope.step(block: () -> Unit) {
        block()
        runCurrent()
    }

    private fun TestScope.reopenTools(s: BuiltInToolsSettings) {
        s.hidePage()
        s.show()
        runCurrent()
    }

    private suspend fun DefaultModelSettings.openOverview(requireRecord: Boolean = false) {
        showSettings(Dest.Overview)
        foreground(true)
        val _ = state.first { it.options != null && (!requireRecord || it.record != null) }
    }

    private fun BuiltInToolsSettings.assertCold() {
        assertNull(cat.value)
        assertFalse(cat.refreshing)
        assertNotNull(cat.initialReadStartedAt)
    }

    private fun toolsCatalog(fn: suspend () -> List<DataToolFamily>): BuiltInToolsService =
        object : FixtureService() {
            override suspend fun catalog() = fn()
        }

    @Test
    fun aRetiredCatalogDenialCannotEvictTheReplacementRead() = runTest {
        val oldResponse = gate()
        var read: suspend () -> List<DataToolFamily> = {
            withContext(NonCancellable) {
                oldResponse.await()
                throw HttpRejection(403, null, null)
            }
        }
        val s = builtInTools(service = toolsCatalog { read() })
        try {
            step { s.show() }
            read = { finance }
            step { s.refresh() }
            assertEquals(finance, s.cat.value)
            step { oldResponse.complete(Unit) }
            assertEquals(finance, s.cat.value)
        } finally {
            oldResponse.complete(Unit)
        }
    }

    @Test
    fun catalogUsesMonotonicClockIndependentlyOfWallClockAndRevalidatesSilentlyWhenFresh() =
        runTest {
            val clock = TestTimeSource()
            var wallMillis = 1_000L
            val refreshed = listOf(DataToolFamily("social", emptyMap()))
            var nextCatalog = CompletableDeferred(finance)
            var reads = 0
            val s =
                builtInTools(
                    service =
                        toolsCatalog {
                            reads++
                            nextCatalog.await()
                        },
                    nowMillis = { wallMillis },
                    catalogClock = clock,
                )
            step { s.show() }
            assertEquals(finance, s.cat.value)
            assertEquals(1, reads)
            wallMillis += 60 * 60_000L
            clock += 2.minutes
            nextCatalog = CompletableDeferred()
            reopenTools(s)
            assertEquals(2, reads)
            assertEquals(finance, s.cat.value)
            assertFalse(s.cat.refreshing)
            assertNull(s.cat.initialReadStartedAt)
            step { nextCatalog.complete(refreshed) }
            assertEquals(refreshed, s.cat.value)
        }

    @Test
    fun openPageRetainsExpiredCatalogAcrossForegroundResumeWhileReentryResetsToColdRead() =
        runTest {
            val clock = TestTimeSource()
            var isAuthorized = true
            var nextCatalog = CompletableDeferred(finance)
            val s =
                builtInTools(
                    service = toolsCatalog { nextCatalog.await() },
                    authorized = { isAuthorized },
                    catalogClock = clock,
                )
            step { s.show() }
            assertEquals(finance, s.cat.value)
            s.setForeground(false)
            clock += 10.minutes
            nextCatalog = CompletableDeferred()
            step { s.setForeground(true) }
            assertEquals(finance, s.cat.value)
            assertTrue(s.cat.refreshing)
            assertNull(s.cat.initialReadStartedAt)
            isAuthorized = false
            step { nextCatalog.completeExceptionally(http(503)) }
            assertFalse(s.cat.refreshing)
            isAuthorized = true
            nextCatalog = CompletableDeferred()
            reopenTools(s)
            s.assertCold()
            val firstColdMark = checkNotNull(s.cat.initialReadStartedAt)
            reopenTools(s)
            assertNotEquals(firstColdMark, checkNotNull(s.cat.initialReadStartedAt))
            step { s.show(foreground = false) }
            assertNull(s.cat.initialReadStartedAt)
            assertFalse(s.cat.refreshing)
        }

    @Test
    fun catalog401And403EvictCachedSnapshot() = runTest {
        val clock = TestTimeSource()
        for (denial in
            listOf<Exception>(
                http(403),
                HttpRejection(401, null, null),
                ApiFailure.Unauthenticated(),
            )) {
            val label = "denial=$denial"
            var failWith: Exception? = null
            var held: CompletableDeferred<List<DataToolFamily>>? = null
            val service = toolsCatalog {
                val pending = held
                if (pending != null) pending.await()
                else {
                    val err = failWith
                    if (err != null) throw err
                    finance
                }
            }
            val s = builtInTools(service = service, catalogClock = clock)
            step { s.show() }
            assertEquals(label, finance, s.cat.value)
            failWith = denial
            step { s.refresh() }
            assertNull(label, s.cat.value)
            assertTrue(label, s.cat.initialFailure)
            assertNull(label, s.cat.refreshFailure)
            failWith = null
            val next = CompletableDeferred<List<DataToolFamily>>()
            held = next
            reopenTools(s)
            assertNull(label, s.cat.value)
            assertNotNull(label, s.cat.initialReadStartedAt)
            step { next.complete(finance) }
            assertEquals(label, finance, s.cat.value)
        }
        val auth = Auth()
        var failDisabled = false
        var failSetEnabled = false
        var holdCatalog: CompletableDeferred<List<DataToolFamily>>? = null
        val wsService =
            object : FixtureService() {
                override suspend fun catalog() = holdCatalog?.await() ?: finance

                override suspend fun disabledTools(): Set<String> =
                    if (failDisabled) throw http(401) else emptySet()

                override suspend fun setEnabled(id: String, enabled: Boolean) =
                    if (failSetEnabled) throw http(401) else enabled
            }
        val tools =
            builtInTools(
                service = wsService,
                authorized = { auth.ok },
                onSessionFailure = { auth.revoke() },
                catalogClock = clock,
            )
        step { tools.show() }
        assertEquals(finance, tools.cat.value)
        val pre401 = CompletableDeferred<List<DataToolFamily>>()
        holdCatalog = pre401
        failDisabled = true
        step { tools.refresh() }
        assertFalse(auth.ok)
        assertNull(tools.cat.value)
        failDisabled = false
        auth.ok = true
        step { pre401.complete(finance) }
        assertNull(tools.cat.value)
        val reloaded = CompletableDeferred<List<DataToolFamily>>()
        holdCatalog = reloaded
        step { tools.show() }
        tools.assertCold()
        step { reloaded.complete(finance) }
        assertEquals(finance, tools.cat.value)
        holdCatalog = null
        failSetEnabled = true
        step { tools.toggle(webSearchTool, false) }
        assertFalse(auth.ok)
        assertNull(tools.cat.value)
        assertTrue(tools.state.value.savingTools.isEmpty())
        failSetEnabled = false
        auth.ok = true
        step { tools.show() }
        assertEquals(finance, tools.cat.value)
        assertEquals(true, tools.state.value.enabled(webSearchTool))
    }

    @Test
    fun persistedToolAndImageCacheTimestampsUseInjectedWallClock() = runTest {
        val cache = settingsCache(settingsFile("settings.preferences_pb"))
        val fixed = 1_700_000_000_123L
        step { builtInTools(cache = cache, nowMillis = { fixed }).show() }
        assertEquals(
            fixed,
            cache
                .load(identity, "built-in-tools-disabled", SetSerializer(String.serializer()))
                ?.readAt,
        )
        assertEquals(
            fixed,
            cache.load(identity, "image-generation-model", String.serializer())?.readAt,
        )
    }

    @Test
    fun proactiveSettingsPersistedCacheUsesInjectedWallClock() = runTest {
        ChatListApiFixture().use { api ->
            ProactiveSettingsApiFixture(api)
            val cache = settingsCache(settingsFile("proactive.preferences_pb"))
            val fixed = 1_700_000_000_456L
            val m =
                ProactiveSettingsModel(
                    backgroundScope,
                    api.service.proactivePreferences,
                    api.identity,
                    cache,
                    authorized = { true },
                    onSessionFailure = {},
                    notice = {},
                    nowMillis = { fixed },
                    clock = TimeSource.Monotonic,
                )
            m.show()
            val _ = m.morningBrief.state.first { it.confirmed != null }
            assertEquals(
                fixed,
                cache
                    .load(
                        api.identity,
                        ProactiveSetting.MorningBrief.cacheKey,
                        ProactivePreference.serializer(),
                    )
                    ?.readAt,
            )
        }
    }

    @Test
    fun workspaceSettingsForwardsWallClockToDefaultModelRefresh() {
        val fixed = 1_700_000_000_789L
        var rejectEmail = false
        runWorkspaceTest(
            nowMillis = { fixed },
            wrap = { api ->
                object : WorkspaceSession by api.service {
                    override val builtInTools = toolsCatalog { finance }

                    override suspend fun emailSubscription() =
                        if (rejectEmail) throw http(401) else api.service.emailSubscription()
                }
            },
        ) { api, ws, store, auth ->
            store.save(
                api.identity,
                DefaultModelRecord(
                    DefaultModelPreference(null, null, emptyMap()),
                    lastRefreshMillis = null,
                ),
            )
            val dm = ws.defaultModel
            dm.openOverview()
            dm.showSettings(null)
            assertEquals(
                fixed,
                dm.state.first { it.record?.lastRefreshMillis != null }.record?.lastRefreshMillis,
            )
            val tools = checkNotNull(ws.builtInTools)
            tools.show()
            val _ = tools.state.first { it.catalog.value == finance }
            rejectEmail = true
            step { ws.emailSubscription.visible(true) }
            assertFalse(auth.ok)
            assertNull(dm.ui.options)
            assertNull(tools.cat.value)
        }
    }

    @Test
    fun defaultModelCatalogEvictsOptionsOn401And403WhileKeepingCatalogOnWrite403() = runTest {
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            var catalogError: Exception? = null
            var writeError: Exception? = null
            val auth = Auth()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun userModels() =
                        catalogError?.let { throw it } ?: api.service.userModels()

                    override suspend fun updateDefaultModelPreference(
                        update: DefaultModelPreferenceUpdate,
                    ) =
                        writeError?.let { throw it }
                            ?: api.service.updateDefaultModelPreference(update)
                }
            val m =
                defaultModelSettings(
                    api,
                    service,
                    "default-model-evict.preferences_pb",
                    auth = auth,
                )
            suspend fun checkCatalogError(
                code: Int,
                expectedAuth: Boolean,
                unavailable: Boolean,
                checkNotUnavailable: Boolean = false,
                trigger: () -> Unit,
            ) {
                catalogError = null
                writeError = null
                auth.ok = true
                m.showSettings(Dest.Overview)
                val _ = m.state.first { it.options != null }
                if (checkNotUnavailable) assertFalse(m.ui.catalogUnavailable)
                catalogError = http(code)
                step(trigger)
                assertEquals(expectedAuth, auth.ok)
                assertNull(m.ui.options)
                assertEquals(unavailable, m.ui.catalogUnavailable)
            }
            fun reforeground() {
                m.foreground(false)
                m.foreground(true)
            }
            m.openOverview(requireRecord = true)
            writeError = http(403)
            m.select("claude-test")
            val rolledBack = m.state.first { it.saveFeedback != null }
            assertNotNull(rolledBack.options)
            assertEquals(DefaultModelNotice.SaveRolledBack, rolledBack.saveFeedback?.value)
            writeError = http(401)
            step { m.select("claude-test") }
            assertFalse(auth.ok)
            assertNull(m.ui.options)
            assertNull(m.ui.pending)
            checkCatalogError(
                401,
                expectedAuth = false,
                unavailable = false,
                trigger = ::reforeground,
            )
            checkCatalogError(
                401,
                expectedAuth = false,
                unavailable = false,
                checkNotUnavailable = true,
            ) {
                m.showSettings(null)
                advanceTimeBy(ContentReadFreshnessMillis)
            }
            checkCatalogError(403, expectedAuth = true, unavailable = true) {
                m.showSettings(null)
                advanceTimeBy(ContentReadFreshnessMillis)
            }
            assertNull(m.ui.record)
        }
    }

    @Test
    fun immediateConversationCatalog401ClearsCatalogReadHandleForRecovery() = runTest {
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            var catalogError: Exception? = null
            val auth = Auth()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun userModels() =
                        catalogError?.let { throw it } ?: api.service.userModels()
                }
            val immediateScope =
                CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
            try {
                val m =
                    defaultModelSettings(
                        api,
                        service,
                        "default-model-immediate.preferences_pb",
                        immediateScope,
                        auth,
                    )
                catalogError = http(401)
                m.foreground(true)
                m.showConversation(true)
                assertFalse(auth.ok)
                assertNull(m.ui.options)
                assertNull(m.ui.catalogReadStartedAt)
                catalogError = null
                auth.ok = true
                m.showConversation(true)
                val _ = m.state.first { it.options != null }
            } finally {
                immediateScope.cancel()
            }
        }
    }

    @Test
    fun settings401CancelsAllRetryingWritesAndOverviewReentryRetriesFailedModelCatalog() {
        var toolSaves = 0
        var modelSaves = 0
        var emailSaves = 0
        var rejectSwitch401 = false
        var failCatalog503 = false
        runWorkspaceTest(
            wrap = { api ->
                object : WorkspaceSession by api.service {
                    override val builtInTools =
                        object : FixtureService() {
                            override suspend fun catalog() = finance

                            override suspend fun setEnabled(id: String, enabled: Boolean): Boolean {
                                toolSaves++
                                throw http(429, 60)
                            }
                        }

                    override suspend fun updateDefaultModelPreference(
                        update: DefaultModelPreferenceUpdate,
                    ): DefaultModelPreference {
                        modelSaves++
                        throw http(429, 60)
                    }

                    override suspend fun updateEmailSubscription(subscribed: Boolean) = run {
                        emailSaves++
                        throw http(429, 60)
                    }

                    override suspend fun activateModelAccount(accountId: String) =
                        if (rejectSwitch401) throw http(401)
                        else api.service.activateModelAccount(accountId)

                    override suspend fun userModels() =
                        if (failCatalog503) throw http(503, 0) else api.service.userModels()
                }
            },
        ) { api, ws, _, auth ->
            SettingsApiFixture(api)
            val proactiveFixture =
                ProactiveSettingsApiFixture(api).apply { morningWriteStatus = 429 }
            val dm = ws.defaultModel
            dm.openOverview(requireRecord = true)
            val tools = checkNotNull(ws.builtInTools)
            tools.show()
            val _ = tools.state.first { it.catalog.value == finance && it.disabled != null }
            val _ = ws.openAccounts()
            val email = ws.emailSubscription
            email.visible(true)
            val initialSubscribed =
                email.state.first { it.read.value != null }.read.value!!.subscribed
            val proactive = checkNotNull(ws.proactive)
            proactive.show()
            val initialMorning =
                proactive.morningBrief.state.first { it.confirmed != null }.confirmed!!.enabled
            val writeStarted = CountDownLatch(1)
            val writeRelease = CountDownLatch(1)
            proactiveFixture.beforeMorningWrite = {
                writeStarted.countDown()
                check(writeRelease.await(10, TimeUnit.SECONDS))
            }
            try {
                proactive.morningBrief.choose(!initialMorning)
                withContext(Dispatchers.IO) { assertTrue(writeStarted.await(10, TimeUnit.SECONDS)) }
                step {
                    tools.toggle(webSearchTool, false)
                    dm.select("claude-test")
                    email.subscribe(!initialSubscribed)
                }
                assertEquals(1, toolSaves)
                assertEquals(1, modelSaves)
                assertEquals(1, emailSaves)
                assertEquals(1, proactiveFixture.writes.size)
                assertFalse(tools.state.value.savingTools.isEmpty())
                assertNotNull(dm.ui.pending)
                assertNotNull(email.state.value.desired)
                assertNotNull(proactive.morningBrief.state.value.choice)
                rejectSwitch401 = true
                step { ws.activate(SettingsApiFixture.alternateAccount) }
                assertFalse(auth.ok)
                assertNull(tools.cat.value)
                assertTrue(tools.state.value.savingTools.isEmpty())
                assertNull(dm.ui.options)
                assertNull(dm.ui.pending)
                assertTrue(ws.uiState.value.switching.isEmpty())
                assertNull(email.state.value.desired)
                assertNull(proactive.morningBrief.state.value.choice)
                writeRelease.countDown()
                step { advanceTimeBy(120_000L) }
                assertEquals(1, toolSaves)
                assertEquals(1, modelSaves)
                assertEquals(1, emailSaves)
                assertEquals(1, proactiveFixture.writes.size)
            } finally {
                writeRelease.countDown()
            }
            dm.showSettings(null)
            rejectSwitch401 = false
            auth.ok = true
            failCatalog503 = true
            step { dm.showSettings(Dest.Overview) }
            assertTrue(dm.ui.catalogUnavailable)
            assertNull(dm.ui.options)
            step { dm.showSettings(Dest.Instructions) }
            failCatalog503 = false
            dm.showSettings(Dest.Overview)
            val _ = dm.state.first { it.options != null }
            assertFalse(dm.ui.catalogUnavailable)
        }
    }

    @Test
    fun preferenceAndBillingNoticesRefreshIndependentImageResourcesUnlessResyncing() {
        var catalogReads = 0
        var disabledReads = 0
        var imageReads = 0
        var planReads = 0
        var paidModels = false
        var image = "gpt-image-2"
        val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
        runWorkspaceTest(
            realtimeInvalidations = invalidations,
            wrap = { api ->
                object : WorkspaceSession by api.service {
                    override val builtInTools =
                        object : FixtureService() {
                            override suspend fun catalog(): List<DataToolFamily> {
                                catalogReads++
                                return finance
                            }

                            override suspend fun disabledTools(): Set<String> {
                                disabledReads++
                                return emptySet()
                            }

                            override suspend fun imageModel(): String {
                                imageReads++
                                return image
                            }

                            override suspend fun paidImageModelsAvailable(): Boolean {
                                planReads++
                                return paidModels
                            }
                        }
                }
            },
        ) { _, ws, _, _ ->
            val tools = checkNotNull(ws.builtInTools)
            step { tools.show() }
            assertEquals(1, catalogReads)
            assertEquals(1, disabledReads)
            assertEquals(1, imageReads)
            assertEquals(1, planReads)
            assertEquals(false, tools.state.value.paidImageModelsAvailable)

            // Billing-only invalidation refreshes only imagePlanRead.
            paidModels = true
            invalidations.emit(WorkspaceSettingsRealtimeInvalidation(billing = true))
            runCurrent()
            assertEquals(1, catalogReads)
            assertEquals(1, disabledReads)
            assertEquals(1, imageReads)
            assertEquals(2, planReads)
            assertEquals(true, tools.state.value.paidImageModelsAvailable)

            val preference = WorkspaceSettingsRealtimeInvalidation(defaultImageModel = true)
            image = "ideogram/v4"
            invalidations.emit(preference)
            runCurrent()
            assertEquals(image, tools.state.value.displayedImage)
            assertEquals(1, catalogReads)
            assertEquals(1, disabledReads)
            assertEquals(2, imageReads)
            assertEquals(2, planReads)

            // Resync refreshes all four slots.
            invalidations.emit(preference.copy(resync = true))
            runCurrent()
            assertEquals(2, catalogReads)
            assertEquals(2, disabledReads)
            assertEquals(3, imageReads)
            assertEquals(3, planReads)

            tools.setForeground(false)
            invalidations.emit(preference)
            runCurrent()
            tools.hidePage()
            tools.setForeground(true)
            invalidations.emit(preference)
            runCurrent()
            assertEquals(3, imageReads)
        }
    }

    @Test
    fun imageNoticeCannotRollBackAChoiceConfirmedDuringItsRead() {
        val invalidations = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
        val release = gate()
        var image = "ideogram/v4"
        var reads = 0
        runWorkspaceTest(
            realtimeInvalidations = invalidations,
            wrap = { api ->
                object : WorkspaceSession by api.service {
                    override val builtInTools =
                        object : FixtureService() {
                            override suspend fun imageModel(): String {
                                val snapshot = image
                                if (++reads == 2) release.await()
                                return snapshot
                            }

                            override suspend fun selectImageModel(id: String) = id.also {
                                image = it
                            }
                        }
                }
            },
        ) { _, ws, _, _ ->
            val tools = checkNotNull(ws.builtInTools)
            step { tools.show() }
            val choice = "google/gemini-nano-banana-3"
            try {
                invalidations.emit(WorkspaceSettingsRealtimeInvalidation(defaultImageModel = true))
                runCurrent()
                assertEquals(2, reads)
                step { tools.chooseImage(choice) }
                assertEquals(choice, tools.state.value.confirmedImage)
            } finally {
                release.complete(Unit)
            }
            runCurrent()
            assertEquals(3, reads)
            assertEquals(choice, tools.state.value.displayedImage)
        }
    }

    private fun TestScope.builtInTools(
        service: BuiltInToolsService = FixtureService(),
        cache: WorkspaceSettingsCache? = null,
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = {},
        nowMillis: () -> Long = System::currentTimeMillis,
        catalogClock: TestTimeSource = TestTimeSource(),
    ) =
        BuiltInToolsSettings(
            backgroundScope,
            service,
            identity,
            cache,
            authorized,
            onSessionFailure,
            nowMillis,
            catalogClock,
            {},
        )

    private fun TestScope.defaultModelSettings(
        api: ChatListApiFixture,
        service: WorkspaceSession,
        fileName: String,
        scope: CoroutineScope = backgroundScope,
        auth: Auth,
    ) =
        DefaultModelSettings(
            scope,
            service,
            api.identity,
            defaultModelStore(fileName),
            { auth.ok },
            { testScheduler.currentTime },
            clock = TimeSource.Monotonic,
        ) {
            if (it is ApiFailure.Unauthenticated || it is ApiFailure.Http && it.status == 401)
                auth.revoke()
        }

    private fun runWorkspaceTest(
        nowMillis: (() -> Long)? = null,
        realtimeInvalidations: Flow<WorkspaceSettingsRealtimeInvalidation> = emptyFlow(),
        wrap: (ChatListApiFixture) -> WorkspaceSession,
        block:
            suspend TestScope.(
                ChatListApiFixture,
                WorkspaceSettingsModel,
                DefaultModelStore,
                Auth,
            ) -> Unit,
    ) = withSettingsSession { api ->
        DefaultModelApiFixture(api)
        val store = defaultModelStore()
        val auth = Auth()
        val model =
            settings(
                api,
                service = wrap(api),
                authorized = { auth.ok },
                onSessionFailure = { auth.revoke() },
                defaultModelStore = store,
                nowMillis = nowMillis ?: { testScheduler.currentTime },
                realtimeInvalidations = realtimeInvalidations,
            )
        block(api, model, store, auth)
    }

    private open class FixtureService : BuiltInToolsService {
        override suspend fun catalog(): List<DataToolFamily> = emptyList()

        override suspend fun disabledTools(): Set<String> = emptySet()

        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean = enabled

        override suspend fun imageModel(): String? = "gpt-image-2"

        override suspend fun selectImageModel(id: String): String = id

        override suspend fun paidImageModelsAvailable() = true
    }

    private companion object {
        val identity = WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a")
    }
}
