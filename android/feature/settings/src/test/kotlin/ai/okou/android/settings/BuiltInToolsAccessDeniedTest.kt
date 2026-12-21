package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import java.nio.file.Files
import kotlin.time.TimeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BuiltInToolsAccessDeniedTest {
    private val identity = WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a")
    private val disabledSerializer = SetSerializer(String.serializer())

    @Test
    fun read403EvictsToolAndImagePreferencesFromMemoryAndDiskCache() = runTest {
        val dir = Files.createTempDirectory("built-in-tools-read-403").toFile()
        try {
            val cache =
                WorkspaceSettingsCache.create(backgroundScope) {
                    dir.resolve("settings.preferences_pb")
                }
            val service = StubService()
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    identity,
                    cache,
                    authorized = { true },
                    onSessionFailure = {},
                    catalogClock = TimeSource.Monotonic,
                    notice = {},
                )

            settings.show()
            val _ =
                settings.state.first {
                    it.disabled != null &&
                        it.confirmedImage != null &&
                        it.paidImageModelsAvailable != null
                }
            runCurrent()
            assertEquals(setOf(webSearchTool), settings.state.value.disabled)
            assertEquals(initialImage, settings.state.value.confirmedImage)
            assertEquals(true, settings.state.value.paidImageModelsAvailable)
            assertEquals(
                setOf(webSearchTool),
                cache.load(identity, "built-in-tools-disabled", disabledSerializer)?.value,
            )
            assertEquals(
                initialImage,
                cache.load(identity, "image-generation-model", String.serializer())?.value,
            )

            service.disabledOverride = { throw ApiFailure.Http(403, null, null, null) }
            service.imageOverride = { throw ApiFailure.Http(403, null, null, null) }
            settings.refresh()
            val evicted = settings.state.first { it.preferencesUnavailable && it.imageUnavailable }
            runCurrent()

            assertNull(evicted.disabled)
            assertTrue(evicted.preferencesUnavailable)
            assertNull(evicted.confirmedImage)
            assertTrue(evicted.imageUnavailable)
            assertNull(cache.load(identity, "built-in-tools-disabled", disabledSerializer))
            assertNull(cache.load(identity, "image-generation-model", String.serializer()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun readImagePlan403ClearsPaidFlagWhileKeepingUnrestrictedPreferencesUsable() = runTest {
        val service = StubService()
        val settings =
            BuiltInToolsSettings(
                backgroundScope,
                service,
                identity,
                cache = null,
                authorized = { true },
                onSessionFailure = {},
                catalogClock = TimeSource.Monotonic,
                notice = {},
            )

        settings.show()
        runCurrent()
        assertEquals(true, settings.state.value.paidImageModelsAvailable)
        assertFalse(settings.state.value.imagePlanUnavailable)

        service.paidOverride = { throw ApiFailure.Http(403, null, null, null) }
        settings.refresh()
        runCurrent()

        val ui = settings.state.value
        assertNull(ui.paidImageModelsAvailable)
        assertTrue(ui.imagePlanUnavailable)
        assertEquals(setOf(webSearchTool), ui.disabled)
        assertEquals(initialImage, ui.confirmedImage)
        assertFalse(ui.imageUnavailable)
    }

    @Test
    fun write403EvictsToolAndImagePreferencesFromMemoryAndDiskCache() = runTest {
        val dir = Files.createTempDirectory("built-in-tools-write-403").toFile()
        try {
            val cache =
                WorkspaceSettingsCache.create(backgroundScope) {
                    dir.resolve("settings.preferences_pb")
                }
            val notices = mutableListOf<SettingsNotice>()
            val service = StubService()
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    identity,
                    cache,
                    authorized = { true },
                    onSessionFailure = {},
                    catalogClock = TimeSource.Monotonic,
                    notice = { notices += it },
                )

            settings.show()
            val _ =
                settings.state.first {
                    it.disabled != null &&
                        it.confirmedImage != null &&
                        it.paidImageModelsAvailable != null
                }
            runCurrent()
            assertEquals(true, settings.state.value.enabled(imageGenerationTool))

            service.setEnabledOverride = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
            service.selectImageOverride = { _ -> throw ApiFailure.Http(403, null, null, null) }

            settings.chooseImage(otherImage)
            val _ = settings.state.first { it.imageUnavailable && it.pendingImage == null }
            runCurrent()
            assertNull(settings.state.value.confirmedImage)
            assertNull(settings.state.value.pendingImage)
            assertTrue(settings.state.value.imageUnavailable)
            assertNull(cache.load(identity, "image-generation-model", String.serializer()))
            assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)

            settings.toggle(webSearchTool, true)
            val _ = settings.state.first { it.preferencesUnavailable && it.savingTools.isEmpty() }
            runCurrent()
            assertNull(settings.state.value.disabled)
            assertTrue(settings.state.value.savingTools.isEmpty())
            assertTrue(settings.state.value.preferencesUnavailable)
            assertNull(cache.load(identity, "built-in-tools-disabled", disabledSerializer))
            assertEquals(
                listOf(SettingsNotice.ImageModelSaveFailed, SettingsNotice.ToolSaveFailed),
                notices,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    private class StubService : BuiltInToolsService {
        var disabledOverride: (suspend () -> Set<String>)? = null
        var imageOverride: (suspend () -> String?)? = null
        var paidOverride: (suspend () -> Boolean)? = null
        var setEnabledOverride: (suspend (String, Boolean) -> Boolean)? = null
        var selectImageOverride: (suspend (String) -> String)? = null

        override suspend fun catalog() = listOf(DataToolFamily("finance", emptyMap()))

        override suspend fun disabledTools(): Set<String> =
            disabledOverride?.invoke() ?: setOf(webSearchTool)

        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean =
            setEnabledOverride?.invoke(id, enabled) ?: enabled

        override suspend fun imageModel(): String? = imageOverride?.invoke() ?: initialImage

        override suspend fun paidImageModelsAvailable(): Boolean = paidOverride?.invoke() ?: true

        override suspend fun selectImageModel(id: String): String =
            selectImageOverride?.invoke(id) ?: id
    }

    private companion object {
        const val initialImage = "openai/gpt-image-2.6-sunburst"
        const val otherImage = "recraft/recraft-v4.1-vector"
    }
}
