package ai.okou.android

import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
import ai.okou.android.instructions.*
import ai.okou.android.settings.*
import ai.okou.android.state.SettingsDestination
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.*
import androidx.lifecycle.compose.*
import androidx.navigationevent.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class StartedLifecycleSideEffectsTest : ActivityFileFixture() {
    @Test
    fun loadNextArtifactPageDefersWhileStartedAndLoadsOnResume() {
        val page = ArtifactPage(emptyList(), "next")
        var requests by mutableIntStateOf(0)
        val lifecycle =
            mountScoped(ScopedTheme.None) {
                val position = rememberLazyListState()
                LoadNextArtifactPage(position, page) { requests++ }
                LazyColumn(Modifier.height(60.dp), state = position) {
                    item(key = "empty") { Text("Empty", Modifier.height(60.dp)) }
                }
            }
        lifecycle.onIdleThenResume { assertEquals(0, requests) }
        awaitCondition { requests == 1 }
    }

    @Test
    fun conversationInlineImageDefersNetworkFetchWhileStarted() = withApiScope { api, scope ->
        val inlineFixture = InlineImageFixture(api).apply { install() }
        val images = InlineArtifactImages(api.service.artifacts, scope) { throw it }
        val request =
            InlineImageRequest(CHAT_PERSONAL, "/artifacts/${inlineFixture.readyReference}", 240)
        val lifecycle = mountScoped(ScopedTheme.None) { images.visibleImageState(request) }
        lifecycle.onIdleThenResume {
            assertEachCount(0, inlineFixture.references.size, inlineFixture.thumbnails.size)
        }
        awaitCondition { inlineFixture.references.isNotEmpty() }
    }

    @Test
    fun settingsPagesDeferOwnershipWhileStartedAndClaimOnResume() = withApiScope { api, scope ->
        val fixture = api.installSettings()
        val toolsReads = AtomicInteger()
        val toolsService =
            object : BuiltInToolsService {
                override suspend fun catalog() =
                    emptyList<DataToolFamily>().also { toolsReads.incrementAndGet() }

                override suspend fun disabledTools() =
                    emptySet<String>().also { toolsReads.incrementAndGet() }

                override suspend fun setEnabled(id: String, enabled: Boolean) = enabled

                override suspend fun imageModel(): String? =
                    null.also { toolsReads.incrementAndGet() }

                override suspend fun selectImageModel(
                    onAttemptFailed: () -> Unit,
                    prepare: () -> String?,
                ) = checkNotNull(prepare())

                override suspend fun paidImageModelsAvailable() =
                    true.also { toolsReads.incrementAndGet() }
            }
        val identity = testIdentity()
        val builtInTools =
            BuiltInToolsSettings(scope, toolsService, identity, null, { true }, { throw it }) {}
        val featureSwitches =
            FeatureSwitchSettings(scope, api.service.settings, { true }, { throw it }, {}, {})
        val modelUsage = ModelUsageSettings(scope, api.service.settings, { true }, { throw it }, {})
        val toolsSnackbar = SnackbarHostState()
        val lifecycle =
            mountScoped(ScopedTheme.Okou) {
                Box(Modifier.size(400.dp, 800.dp)) {
                    Column {
                        BuiltInToolsPage("My Space", builtInTools, toolsSnackbar) {}
                        Box(Modifier.height(200.dp)) {
                            FeatureSwitchPage(featureSwitches, actionsEnabled = true)
                        }
                        ModelUsagePage("My Space", modelUsage, timezone = "Asia/Tokyo")
                    }
                }
            }
        lifecycle.onIdleThenResume {
            assertEachCount(0, toolsReads.get(), fixture.labReads.get())
            assertTrue(fixture.modelUsageReads.isEmpty())
            assertNull(modelUsage.state.value.timezone)
        }
        awaitCondition {
            builtInTools.state.value.let {
                it.catalog.value != null &&
                    it.disabled != null &&
                    it.paidImageModelsAvailable != null
            } &&
                featureSwitches.state.value.catalog.value != null &&
                modelUsage.state.value.let { it.data.value != null && it.timezone == "Asia/Tokyo" }
        }
        val afterFirstTools = toolsReads.get()
        val afterFirstFeature = fixture.labReads.get()
        val afterFirstUsage = fixture.modelUsageReads.size
        lifecycle.pauseAndWait()
        lifecycle.resume()
        awaitCondition {
            toolsReads.get() > afterFirstTools &&
                fixture.labReads.get() > afterFirstFeature &&
                fixture.modelUsageReads.size > afterFirstUsage
        }
    }

    @Test
    fun effectiveSwitchWaitSurvivesChatAndSettingsHandoffWhilePaused() =
        withApiScope { api, scope ->
            var reads = 0
            val service =
                object : TestWorkspaceSettingsService(api.service.settings) {
                    override suspend fun recoverySubscriptions() =
                        ModelAccountSubscriptions(emptyList())

                    override suspend fun featureSwitches(): EnabledFeatureSwitches {
                        reads++
                        throw httpError(429, retryAfter = 9)
                    }
                }
            val preferences =
                PreferenceDataStoreFactory.create(scope = scope) {
                    temporary.root.resolve("defaults.preferences_pb")
                }
            val model = compose.runOnUiThread {
                WorkspaceSettingsModel(
                    service,
                    api.identity,
                    DefaultModelStore(preferences, scope),
                    initialWorkspaceAdmin = false,
                    readWorkspaceAdmin = { false },
                    authorized = { true },
                    onSessionFailure = { throw it },
                )
            }
            var inSettings by mutableStateOf(false)
            var mounted by mutableStateOf(true)
            try {
                val lifecycle =
                    mountScoped(ScopedTheme.None) {
                        if (mounted) {
                            WorkspaceSettingsVisibility(
                                model,
                                if (inSettings) SettingsDestination.ModelAccounts else null,
                                settingsMounted = { false },
                                conversationVisible = !inSettings,
                            )
                        }
                    }
                lifecycle.onIdleThenResume { assertEquals(0, reads) }
                lifecycle.onIdle { assertEquals(1, reads) }
                lifecycle.pauseAndWait()
                updateAndSettle { inSettings = true }
                lifecycle.resumeAndWait()
                updateAndSettle { inSettings = false }
                lifecycle.onIdle { assertEquals(1, reads) }
                lifecycle.pauseAndWait()
                updateAndSettle { mounted = false }
                lifecycle.onIdle {
                    assertNull(model.uiState.value.conversationOptions.initialReadStartedAt)
                }
            } finally {
                compose.runOnUiThread { model.viewModelScope.cancel() }
            }
        }

    @Test
    fun customConnectorAuthorizationSheetDefersBrowserLaunchWhileStarted() {
        withHttpsServer({ request ->
            if (
                request.requestUrl?.encodedPath == "/api/custom-connectors/custom-1/oauth2/start" &&
                    request.method == "POST"
            ) {
                """{"result":"authorization","authorizationUrl":"https://provider.example/auth","oauthAttemptId":"attempt-1"}"""
                    .toJsonResponse()
            } else MockResponse().setResponseCode(404)
        }) { transport, _ ->
            ApiTransport(transport.server.url("/"), { "connector-test" }, version = "0.1.0").use {
                apiTransport ->
                withMainScope { scope ->
                    val authorization =
                        CustomConnectorAuthorization(
                            ConnectorService(apiTransport) {},
                            scope,
                            onSessionFailure = { throw it },
                        )
                    val connector =
                        CustomConnectorDefinition(
                            "custom-1",
                            "_crm",
                            "CRM",
                            null,
                            CustomConnectorAuthMode.OAuth,
                            emptyList(),
                            false,
                            null,
                            updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
                        )
                    try {
                        val lifecycle =
                            mountScoped(ScopedTheme.Okou) {
                                val current by authorization.state.collectAsStateWithLifecycle()
                                current?.let {
                                    CustomConnectorAuthorizationSheet(authorization, it, {})
                                }
                            }
                        compose.runOnIdle {
                            authorization.open(connector, account = null, connectionId = null)
                            authorization.startOAuth()
                        }
                        awaitCondition {
                            authorization.state.value?.step is
                                CustomConnectorAuthorizationStep.Browser
                        }
                        lifecycle.onIdleThenResume {
                            assertEquals(false, authorization.state.value?.browserOpened)
                            assertNull(authorization.state.value?.problem)
                            assertNull(shadowOf(compose.activity).peekNextStartedActivity())
                        }
                        awaitCondition {
                            val state = authorization.state.value
                            state != null &&
                                (state.browserOpened ||
                                    state.problem == ConnectorProblem.BrowserUnavailable)
                        }
                    } finally {
                        compose.runOnUiThread { authorization.clear() }
                    }
                }
            }
        }
    }

    private enum class ScopedTheme {
        None,
        Material,
        Okou,
    }

    private inner class ScopedLifecycle {
        var maxState by mutableStateOf(Lifecycle.State.STARTED)

        fun resume() = compose.runOnIdle { maxState = Lifecycle.State.RESUMED }

        fun resumeAndWait() {
            resume()
            compose.waitForIdle()
        }

        fun pauseAndWait() = updateAndSettle { maxState = Lifecycle.State.STARTED }

        fun stopAndWait() = updateAndSettle { maxState = Lifecycle.State.CREATED }

        fun onIdle(block: () -> Unit) {
            compose.waitForIdle()
            compose.runOnIdle(block)
        }

        fun onIdleThenResume(block: () -> Unit) = onIdle {
            block()
            maxState = Lifecycle.State.RESUMED
        }
    }

    private fun mountScoped(
        theme: ScopedTheme = ScopedTheme.Material,
        content: @Composable () -> Unit,
    ): ScopedLifecycle =
        ScopedLifecycle().also { lifecycle ->
            compose.setContent {
                val body: @Composable () -> Unit = {
                    ScopedEntryLifecycleOwner(lifecycle.maxState, content = content)
                }
                when (theme) {
                    ScopedTheme.None -> body()
                    ScopedTheme.Material -> MaterialTheme(content = body)
                    ScopedTheme.Okou -> OkouTheme(content = body)
                }
            }
        }

    private inline fun withMainScope(block: (CoroutineScope) -> Unit) =
        withFixtureScope(Job() + Dispatchers.Main.immediate) { block(it) }

    private fun withApiScope(block: (ChatListApiFixture, CoroutineScope) -> Unit) =
        ChatListApiFixture().use { api -> withMainScope { block(api, it) } }

    private fun withHttpsServer(
        onRequest: (RecordedRequest) -> MockResponse,
        block: (FixtureHttpsServer, CopyOnWriteArrayList<String>) -> Unit,
    ) {
        val paths = CopyOnWriteArrayList<String>()
        FixtureHttpsServer().use { transport ->
            transport.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        paths += request.path.orEmpty()
                        return onRequest(request)
                    }
                }
            transport.server.start()
            block(transport, paths)
        }
    }

    private fun testIdentity() =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")

    private fun awaitCondition(condition: () -> Boolean) =
        waitIdle(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
}
