package ai.okou.android.cache

import ai.okou.android.api.expectFailure
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkspaceSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()
    private val file
        get() = temporary.root.resolve("directory.json")

    private fun snapshot(scope: String = "member", checkCurrent: () -> Unit = {}) =
        WorkspaceSnapshot(
            AuthorizedSnapshotFile(temporary.root, file.name, "directory", scope, checkCurrent),
            Dispatchers.IO,
            Mutex(),
        )

    @Serializable private data class Page(val name: String, val cursor: String? = null)

    @Test
    fun existingEnvelopeRequiresMatchingScopeAndKeepsDefaultFieldsOnRewrite() = runTest {
        val envelope = """{"authorization":"member","snapshot":{"name":"Laptop","cursor":null}}"""
        file.writeText("""{"authorization":"member","snapshot":{"name":"Desktop","cursor":"1"}}""")
        val serializer = Page.serializer()
        assertNull(snapshot("restricted").read(serializer))
        assertEquals(Page("Desktop", "1"), snapshot().read(serializer))
        snapshot().write(serializer, Page("Laptop"))
        assertEquals(Json.parseToJsonElement(envelope), Json.parseToJsonElement(file.readText()))
    }

    @Test
    fun missingAndCorruptFilesCanBeReplacedAndEvicted() = runTest {
        val cache = snapshot()
        assertNull(cache.read(String.serializer()))
        file.writeText("{")
        assertNull(cache.read(String.serializer()))
        cache.write(String.serializer(), "confirmed")
        assertEquals("confirmed", snapshot().read(String.serializer()))
        cache.write(String.serializer(), null)
        assertFalse(file.exists())
    }

    @Test
    fun admittedWithdrawalFinishesBeforeReplacementEvenWhenObserverIsCancelled() = runTest {
        val serializer = String.serializer()
        val lock = Mutex()
        val dispatcher = StandardTestDispatcher(testScheduler)
        var retired = false
        fun handle(checkCurrent: () -> Unit) =
            WorkspaceSnapshot(
                AuthorizedSnapshotFile(
                    temporary.root,
                    file.name,
                    "directory",
                    "member",
                    checkCurrent,
                ),
                dispatcher,
                lock,
            )
        val old = handle { if (retired) throw CancellationException() }
        old.write(serializer, "denied")
        val withdrawal = async(start = CoroutineStart.UNDISPATCHED) { old.withdraw() }
        retired = true
        withdrawal.cancel()
        val next = handle {}
        assertNull(next.read(serializer))
        withdrawal.join()
        next.write(serializer, "fresh")
        expectFailure<CancellationException> { old.withdraw() }
        assertEquals("fresh", next.read(serializer))
    }

    @Test
    fun failedEvictionReportsAnIoError() = runTest {
        temporary.newFolder(file.name).resolve("child").writeText("occupied")
        expectFailure<IOException> { snapshot().write(String.serializer(), null) }
    }

    private fun duringEncoding(action: () -> Unit) =
        object : KSerializer<String> by String.serializer() {
            override fun serialize(encoder: Encoder, value: String) {
                encoder.encodeString(value)
                action()
            }
        }

    @Test
    fun cancellationDuringEncodingPreservesThePreviousCommit() = runTest {
        val cache = snapshot()
        cache.write(String.serializer(), "confirmed")
        val writer = async {
            val caller = coroutineContext.job
            cache.write(duringEncoding { caller.cancel() }, "cancelled")
        }
        expectFailure<CancellationException> { writer.await() }
        assertEquals("confirmed", snapshot().read(String.serializer()))
    }

    @Test
    fun lossOfOwnershipBeforeCommitRollsBackTheWrite() = runTest {
        var current = true
        val cache = snapshot { if (!current) throw CancellationException() }
        cache.write(String.serializer(), "confirmed")
        expectFailure<CancellationException> {
            cache.write(duringEncoding { current = false }, "retired")
        }
        assertEquals("confirmed", snapshot().read(String.serializer()))
    }
}
