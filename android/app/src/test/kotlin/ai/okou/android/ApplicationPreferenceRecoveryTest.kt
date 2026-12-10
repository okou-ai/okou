package ai.okou.android

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.DefaultModelRecord
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ApplicationPreferenceRecoveryTest {
    private val app
        get() = ApplicationProvider.getApplicationContext<TestOkouApplication>()

    private val identity = WorkspaceIdentity("https://api.okou.ai", "user", "session", "workspace")

    @Test
    fun projectExpansionAcceptsEditsAfterCorruption() = runBlocking {
        seedCorruptPreferences("project-expansion")
        val store = app.projectExpansionStore

        assertEquals(emptySet<String>(), store.observe(identity).first())
        store.setExpanded(identity, "project", expanded = true)
        assertEquals(setOf("project"), store.observe(identity).first())
    }

    @Test
    fun recentSearchesAcceptNewEntriesAfterCorruption() = runBlocking {
        seedCorruptPreferences("workspace-search-recents")
        val store = app.searchRecents

        assertEquals(emptyList<String>(), store.observe(identity).first())
        store.record(identity, "thread")
        assertEquals(listOf("thread"), store.observe(identity).first())
    }

    @Test
    fun defaultModelCacheAcceptsNewRecordsAfterCorruption() = runBlocking {
        seedCorruptPreferences("default-model")
        val store = app.defaultModelStore

        assertEquals(DefaultModelRecord(), store.load(identity))
        val record = DefaultModelRecord(lastRefreshMillis = 1234)
        store.save(identity, record)
        assertEquals(record, store.load(identity))
    }

    private fun seedCorruptPreferences(name: String) {
        // A protobuf map entry whose declared size exceeds the available bytes.
        app.noBackupFilesDir.resolve("$name.preferences_pb").writeBytes(byteArrayOf(10, 5, 10))
    }
}
