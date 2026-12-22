package ai.okou.android.auth

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.settings.ConversationSwitches
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.WorkspaceSettingsModel
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class WorkspaceFeatureSwitchesTest : SessionModelTestFixture() {
    private fun withSettingsSwitchTest(
        tempPrefix: String,
        configure: (Resource) -> Unit = {},
        readEnabled: suspend () -> Set<String>,
        block:
            suspend TestScope.(
                WorkspaceFeatureSwitches,
                WorkspaceSettingsModel,
            ) -> Unit,
    ) {
        check(configure = configure) { model, resources ->
            runCurrent()
            val store = ViewModelStore()
            val dir = createTempDirectory(tempPrefix).toFile()
            try {
                val switches = WorkspaceFeatureSwitches(readEnabled = readEnabled)
                store.put("switches", switches)
                val defaultModelStore =
                    DefaultModelStore(
                        PreferenceDataStoreFactory.create(scope = backgroundScope) {
                            File(dir, "default-model.preferences_pb")
                        },
                        backgroundScope,
                    )
                val settings =
                    WorkspaceSettingsModel(
                        resources.last(),
                        checkNotNull(model.uiState.value.ready).identity,
                        defaultModelStore,
                        initialWorkspaceAdmin = false,
                        readWorkspaceAdmin = { false },
                        authorized = { true },
                        onSessionFailure = { throw it },
                        workspaceFeatureSwitches = switches,
                    )
                store.put("settings", settings)
                block(switches, settings)
            } finally {
                try {
                    withContext(NonCancellable) { store.clearAndJoin() }
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun unrelatedSwitchChangeKeepsSettingsUnavailable() {
        var failRead = false
        withSettingsSwitchTest(
            tempPrefix = "switches-unrelated",
            readEnabled = {
                if (failRead) throw ApiFailure.Network(IOException("offline"))
                setOf(
                    "usageSubscriptionTokens",
                    "futureFeature",
                )
            },
        ) { switches, settings ->
            // Seed a confirmed full snapshot, then force subsequent visits to fail.
            switches.read()
            runCurrent()
            failRead = true

            settings.showConversation(true)
            settings.uiState.first { it.conversationOptions.unavailable }

            switches.markDisabled("futureFeature")
            runCurrent()
            assertTrue(settings.uiState.value.conversationOptions.unavailable)
            assertNull(settings.uiState.value.conversationOptions.value)
        }
    }

    @Test
    fun partialSwitchUpdateDoesNotFabricateUnconfirmedSettingsSwitches() {
        var failRead = true
        withSettingsSwitchTest(
            tempPrefix = "switches-settings",
            configure = { resource ->
                resource.readFeatureSwitches = { throw ApiFailure.Network(IOException("offline")) }
            },
            readEnabled = {
                if (failRead) throw ApiFailure.Network(IOException("offline"))
                setOf("_debug", "markdownHtmlPreview")
            },
        ) { switches, settings ->
            settings.showConversation(true)
            settings.uiState.first { it.conversationOptions.unavailable }
            assertNull(settings.uiState.value.conversationOptions.value)

            switches.applyEffective(mapOf("_debug" to true))
            runCurrent()
            assertNull(settings.uiState.value.conversationOptions.value)

            failRead = false
            switches.read()
            val populated = settings.uiState.first { it.conversationOptions.value != null }
            assertEquals(
                ConversationSwitches(
                    debug = true,
                    usageSubscriptionTokens = false,
                    markdownHtmlPreview = true,
                ),
                populated.conversationOptions.value,
            )
            switches.applyEffective(mapOf("_geminiAntigravity" to true))
            runCurrent()
            assertEquals(
                checkNotNull(populated.conversationOptions.value).copy(googleAi = true),
                settings.uiState.value.conversationOptions.value,
            )
        }
    }
}
