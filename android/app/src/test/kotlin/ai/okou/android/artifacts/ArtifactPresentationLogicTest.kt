package ai.okou.android.artifacts

import ai.okou.android.*
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class ArtifactPresentationLogicTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun supportsPdfPasswordUnlockMatchesApiLevelAndSExtensionMatrix() {
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 29) { 15 })
        assertFalse(supportsPdfPasswordUnlock(sdkInt = 30) { 12 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 30) { 13 })
        assertTrue(supportsPdfPasswordUnlock(sdkInt = 35) { 0 })
    }

    @Test
    fun copyLocalFileToOutputHandlesSuccessSecurityAndProviderExceptions() = runBlocking {
        val payload = byteArrayOf(7, 8, 9)
        val existing = temporary.newFile("export.bin").apply { writeBytes(payload) }
        val output = ByteArrayOutputStream()
        assertEquals(ArtifactSaveResult.Saved, copyLocalFileToOutput(existing) { output })
        assertTrue(payload.contentEquals(output.toByteArray()))
        val actual = copyLocalFileToOutput(existing) { throw SecurityException("denied") }
        assertEquals(ArtifactSaveResult.Denied, actual)
        val actualValue =
            copyLocalFileToOutput(existing) { throw IllegalArgumentException("broken provider") }
        assertEquals(ArtifactSaveResult.Failed, actualValue)
        assertEquals(ArtifactSaveResult.Failed, copyLocalFileToOutput(existing) { null })
    }
}
