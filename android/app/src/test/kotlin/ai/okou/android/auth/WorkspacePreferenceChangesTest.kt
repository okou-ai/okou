package ai.okou.android.auth

import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.chat.ChatChanges
import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.state.SettingsDestination
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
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
            session.foregroundChanged(true)
            runCurrent()
            val first = session.readyWorkspace()
            val source = resources.single().realtime
            first.updates.foreground(true)
            runCurrent()
            source.invalidate(notice)
            runCurrent()
            assertEquals(emptyList<String>(), reads)

            first.instructions.open()
            runCurrent()
            first.instructions.edit("Local draft")
            source.invalidate(notice)
            runCurrent()
            val edited = first.instructions.uiState.value
            assertEquals("Local draft", edited.content)
            assertEquals("org-a-2", edited.saved?.content)

            session.foregroundChanged(false)
            source.invalidate(notice)
            runCurrent()
            assertEquals(2, reads.size)
            session.foregroundChanged(true)
            source.invalidate(notice.copy(resync = true))
            runCurrent()
            first.instructions.discardEdits(edited.draftRevision)
            assertEquals("org-a-3", first.instructions.uiState.value.content)
            first.instructions.closePanel()
            source.invalidate(ChatChanges(resync = true))
            runCurrent()
            assertEquals(3, reads.size)

            session.chooseWorkspace("org-b", session.uiState.value.generation)
            runCurrent()
            val second = session.readyWorkspace()
            second.updates.foreground(true)
            runCurrent()
            second.instructions.open()
            runCurrent()
            source.invalidate(notice)
            runCurrent()
            assertEquals("org-b-4", second.instructions.uiState.value.content)
            resources.last().realtime.invalidate(ChatChanges(resync = true))
            runCurrent()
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
            session.foregroundChanged(true)
            runCurrent()
            val workspace = session.readyWorkspace()
            workspace.updates.foreground(true)
            runCurrent()
            val defaults = workspace.settings.defaultModel
            defaults.showSettings(SettingsDestination.Overview)
            defaults.state.first { it.selectedModel == "model-1" }
            source.invalidate(ChatChanges(personalInstructions = true, defaultImageModel = true))
            runCurrent()
            assertEquals(1, reads)

            val notice = ChatChanges(defaultModel = true)
            try {
                repeat(4) {
                    source.invalidate(notice)
                    runCurrent()
                }
                assertEquals(2, reads)
            } finally {
                release.complete(Unit)
            }
            runCurrent()
            assertEquals("model-3", defaults.state.value.selectedModel)

            defaults.showSettings(SettingsDestination.BuiltInTools)
            source.invalidate(notice.copy(resync = true))
            runCurrent()
            assertEquals(3, reads)
            defaults.showSettings(null)
            defaults.showConversation(true)
            runCurrent()
            assertEquals("model-4", defaults.state.value.selectedModel)
            source.invalidate(notice.copy(resync = true))
            runCurrent()
            assertEquals("model-5", defaults.state.value.selectedModel)
        }
    }
}
