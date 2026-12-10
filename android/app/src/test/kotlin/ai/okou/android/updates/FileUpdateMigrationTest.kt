package ai.okou.android.updates

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35])
class FileUpdateMigrationTest {
    @get:Rule val files = TemporaryFolder()

    private val legacy
        get() = files.root.resolve("files/updates")

    private val target
        get() = files.root.resolve("no_backup/updates")

    private val blocked = UpdateRecord("0.12.0", blocked = true, minimum = "0.13.0")

    @Test
    fun migratesTheRequiredDecisionAndReopensWithoutLegacyFiles() = runBlocking {
        seedLegacy()
        legacy.resolve("old.apk").writeText("disposable APK")
        legacy.resolve("unfinished.part").writeText("disposable transfer")

        assertEquals(blocked, FileUpdateStore(target, legacyDirectory = legacy).load())
        assertFalse(legacy.exists())
        assertEquals(blocked, FileUpdateStore(target).load())
    }

    @Test
    fun migratesALegacyAtomicFileBackup() = runBlocking {
        seedLegacy("state.json.bak")

        assertEquals(blocked, FileUpdateStore(target, legacyDirectory = legacy).load())
        assertFalse(legacy.exists())
        assertEquals(blocked, FileUpdateStore(target).load())
    }

    @Test
    fun existingTargetTakesPrecedenceAndCleansLegacyFiles() = runBlocking {
        seedLegacy()
        val current = UpdateRecord("0.12.0", checkedAt = 1234)
        val store = FileUpdateStore(target, legacyDirectory = legacy)
        store.save(current)

        assertEquals(current, store.load())
        assertFalse(legacy.exists())
    }

    @Test
    fun targetBackupTakesPrecedenceOverLegacyState() = runBlocking {
        seedLegacy()
        val current = UpdateRecord("0.12.0", checkedAt = 5678)
        assertTrue(target.mkdirs())
        target.resolve("state.json.bak").writeText(Json.encodeToString(current))

        assertEquals(current, FileUpdateStore(target, legacyDirectory = legacy).load())
        assertFalse(legacy.exists())
        assertEquals(current, FileUpdateStore(target).load())
    }

    @Test
    fun corruptLegacyStateIsRemovedAndCanBeReplaced() = runBlocking {
        assertTrue(legacy.mkdirs())
        legacy.resolve("state.json").writeText("""{"installedVersion":""")
        val store = FileUpdateStore(target, legacyDirectory = legacy)

        assertNull(store.load())
        assertFalse(legacy.exists())
        store.save(blocked)
        assertEquals(blocked, FileUpdateStore(target).load())
    }

    @Test
    fun failedCommitKeepsTheLegacyDecisionUntilMigrationCanSucceed() = runBlocking {
        seedLegacy()
        val obstruction = target.resolve("state.json")
        assertTrue(obstruction.mkdirs())

        assertEquals(blocked, FileUpdateStore(target, legacyDirectory = legacy).load())
        assertTrue(legacy.resolve("state.json").isFile)

        assertTrue(obstruction.delete())
        assertEquals(blocked, FileUpdateStore(target, legacyDirectory = legacy).load())
        assertFalse(legacy.exists())
        assertEquals(blocked, FileUpdateStore(target).load())
    }

    private fun seedLegacy(name: String = "state.json") {
        assertTrue(legacy.mkdirs())
        legacy.resolve(name).writeText(Json.encodeToString(blocked))
    }
}
