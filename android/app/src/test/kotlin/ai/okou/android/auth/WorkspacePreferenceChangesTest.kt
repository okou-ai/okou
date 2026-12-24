package ai.okou.android.auth

import ai.okou.android.TestChatComposerService
import ai.okou.android.TestRealtimeService
import ai.okou.android.chat.ChatChanges
import ai.okou.android.completeOnExit
import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.runStep
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.state.SettingsDestination
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspacePreferenceChangesTest : SessionModelTestFixture() {
    @Test
    fun instructionsFollowOnlyTheOpenForegroundWorkspaceAndCatchUpOnReconnect() {
        val notice = ChatChanges(personalInstructions = true)
        val reads = mutableListOf<String>()
        check(
            configure = { resource ->
                val org = resource.identity.workspaceId
                resource.readInstructions = {
                    reads += org
                    PersonalInstructions(
                        org,
                        "user-a",
                        "$org-${reads.size}",
                        "2026-12-07T00:00:00Z",
                        "v${reads.size}",
                    )
                }
            },
        ) { session, resources ->
            runStep { session.foregroundChanged(true) }
            val first = session.readyWorkspace()
            val source = resources.single().realtime
            runStep { first.updates.foreground(true) }
            runStep { source.invalidate(notice) }
            assertEquals(emptyList<String>(), reads)

            runStep { first.instructions.open() }
            first.instructions.edit("Local draft")
            runStep { source.invalidate(notice) }
            val edited = first.instructions.uiState.value
            assertEquals("Local draft", edited.content)
            assertEquals("org-a-2", edited.saved?.content)

            session.foregroundChanged(false)
            runStep { source.invalidate(notice) }
            assertEquals(2, reads.size)
            session.foregroundChanged(true)
            runStep { source.invalidate(notice.copy(resync = true)) }
            first.instructions.discardEdits(edited.draftRevision)
            assertEquals("org-a-3", first.instructions.uiState.value.content)
            first.instructions.closePanel()
            runStep { source.invalidate(ChatChanges(resync = true)) }
            assertEquals(3, reads.size)

            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            val second = session.readyWorkspace()
            runStep { second.updates.foreground(true) }
            runStep { second.instructions.open() }
            runStep { source.invalidate(notice) }
            assertEquals("org-b-4", second.instructions.uiState.value.content)
            runStep { resources.last().realtime.invalidate(ChatChanges(resync = true)) }
            assertEquals("org-b-5", second.instructions.uiState.value.content)
            assertEquals(listOf("org-a", "org-a", "org-a", "org-b", "org-b"), reads)
        }
    }

    @Test
    fun visibleDefaultCoalescesModelChangesAndIgnoresUnrelatedPreferences() {
        val source = TestRealtimeService()
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val factory = WorkspaceSessionFactory { identity, tokens ->
            val resource = Resource(identity, tokens, TestChatComposerService(), source)
            object : WorkspaceSession by resource {
                override suspend fun userModels(): UserModelCatalog {
                    val model = "model-${++reads}"
                    if (reads == 2) release.await()
                    return UserModelCatalog(
                        DefaultModelPreference(model, null, emptyMap()),
                        emptyList(),
                    )
                }
            }
        }
        check(workspaceFactory = factory) { session, _ ->
            runStep { session.foregroundChanged(true) }
            val workspace = session.readyWorkspace()
            runStep { workspace.updates.foreground(true) }
            val defaults = workspace.settings.defaultModel
            defaults.showSettings(SettingsDestination.Overview)
            defaults.state.first { it.selectedModel == "model-1" }
            source.invalidate(ChatChanges(personalInstructions = true, defaultImageModel = true))
            runCurrent()
            assertEquals(1, reads)

            val notice = ChatChanges(defaultModel = true)
            completeOnExit(release) {
                repeat(4) {
                    runStep { source.invalidate(notice) }
                }
                assertEquals(2, reads)
            }
            runCurrent()
            assertEquals("model-3", defaults.state.value.selectedModel)

            defaults.showSettings(SettingsDestination.BuiltInTools)
            runStep { source.invalidate(notice.copy(resync = true)) }
            assertEquals(3, reads)
            defaults.showSettings(null)
            runStep { defaults.showConversation(true) }
            assertEquals("model-4", defaults.state.value.selectedModel)
            runStep { source.invalidate(notice.copy(resync = true)) }
            assertEquals("model-5", defaults.state.value.selectedModel)
        }
    }
}
