@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.FixtureHttpsServer
import ai.okou.android.MockApiCommands
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.SuspendGate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.testApiTransport
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.rules.TemporaryFolder

internal class GatedModelTokens : WorkspaceTokenProvider {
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

internal class SettingsTestApi(
    val identity: WorkspaceIdentity,
    val service: CanonicalWorkspaceSettingsService,
)

internal fun runSettingsApiTest(
    respond: (RecordedRequest) -> MockResponse?,
    readOrgMembers: suspend () -> List<WorkspaceMemberProfile> = { emptyList() },
    tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "fixture-token" },
    block: suspend TestScope.(SettingsTestApi) -> Unit,
) =
    FixtureHttpsServer().use { https ->
        val server = https.server
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    respond(request) ?: MockResponse().setResponseCode(404)
            }
        server.start()
        val origin = server.url("/")
        val identity =
            WorkspaceIdentity(origin.toString(), "user-a", "session-a", "org-a", "member")
        server.testApiTransport(tokens = tokens).use { transport ->
            CanonicalWorkspaceSettingsService(transport, origin, readOrgMembers).use { service ->
                runTest { block(SettingsTestApi(identity, service)) }
            }
        }
    }

internal fun SettingsApiFixture.installProactiveSettings() =
    ProactiveSettingsApiFixture().also { commands.interceptCommand(it::respond) }

internal fun withDefaultModel(
    block: suspend TestScope.(SettingsTestApi, DefaultModelApiFixture) -> Unit,
) {
    val fixture = DefaultModelApiFixture(MockApiCommands())
    runSettingsApiTest({ fixture.commands.commandResponse(it) }) { api -> block(api, fixture) }
}

internal fun TemporaryFolder.modelStore(scope: CoroutineScope) =
    DefaultModelStore(
        PreferenceDataStoreFactory.create(scope = scope) {
            newFolder().resolve("default-model.preferences_pb")
        },
        scope,
    )

internal fun TestScope.settingsCache(temporary: TemporaryFolder): WorkspaceSettingsCache {
    val file = temporary.newFolder().resolve("settings.preferences_pb")
    return WorkspaceSettingsCache.create(backgroundScope) { file }
}

internal inline fun TestScope.runStep(action: () -> Unit) {
    action()
    runCurrent()
}

internal fun TestScope.advanceAndRun(millis: Long) {
    advanceTimeBy(millis)
    runCurrent()
}

internal inline fun TestScope.expectAfter(millis: Long, expectation: () -> Unit) {
    advanceAndRun(millis)
    expectation()
}
