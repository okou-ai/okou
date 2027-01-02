package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.runStep
import ai.okou.android.settings.*
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import java.io.*
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceFeatureSwitchesTest : SessionModelTestFixture() {
    private fun withSettingsSwitchTest(
        tempPrefix: String,
        configure: (Resource) -> Unit = {},
        readEnabled: suspend () -> Set<String>,
        block: suspend TestScope.(WorkspaceFeatureSwitches, WorkspaceSettingsModel) -> Unit,
    ) {
        check(configure = configure) { model, resources ->
            runCurrent()
            val store = ViewModelStore()
            val dir = createTempDirectory(tempPrefix).toFile()
            try {
                val switches = WorkspaceFeatureSwitches(readEnabled = readEnabled)
                store.put("switches", switches)
                val preferences =
                    PreferenceDataStoreFactory.create(scope = backgroundScope) {
                        File(dir, "default-model.preferences_pb")
                    }
                val defaultModelStore = DefaultModelStore(preferences, backgroundScope)
                val settings =
                    WorkspaceSettingsModel(
                        resources.last().settings,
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
                setOf("usageSubscriptionTokens", "futureFeature")
            },
        ) { switches, settings ->
            // Seed a confirmed full snapshot, then force subsequent visits to fail.
            runStep { switches.read() }
            failRead = true

            settings.visible(null, conversationVisible = true)
            settings.uiState.first { it.conversationOptions.unavailable }

            runStep { switches.markDisabled("futureFeature") }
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
                resource.settings =
                    object : WorkspaceSettingsService by resource.settings {
                        override suspend fun featureSwitches(): EnabledFeatureSwitches =
                            throw ApiFailure.Network(IOException("offline"))
                    }
            },
            readEnabled = {
                if (failRead) throw ApiFailure.Network(IOException("offline"))
                setOf("_debug", "hideChatReplyAvatar")
            },
        ) { switches, settings ->
            settings.visible(null, conversationVisible = true)
            settings.uiState.first { it.conversationOptions.unavailable }
            assertNull(settings.uiState.value.conversationOptions.value)

            runStep { switches.applyEffective(mapOf("_debug" to true)) }
            assertNull(settings.uiState.value.conversationOptions.value)

            failRead = false
            switches.read()
            val populated = settings.uiState.first { it.conversationOptions.value != null }
            val expectedValue =
                ConversationSwitches(
                    debug = true,
                    usageSubscriptionTokens = false,
                    hideChatReplyAvatar = true,
                )
            assertEquals(expectedValue, populated.conversationOptions.value)
            runStep { switches.applyEffective(mapOf("chatForms" to true)) }
            val expected = checkNotNull(populated.conversationOptions.value).copy(chatForms = true)
            assertEquals(expected, settings.uiState.value.conversationOptions.value)
            runStep { switches.applyEffective(mapOf("hideChatReplyAvatar" to false)) }
            assertEquals(
                expected.copy(hideChatReplyAvatar = false),
                settings.uiState.value.conversationOptions.value,
            )
        }
    }
}
