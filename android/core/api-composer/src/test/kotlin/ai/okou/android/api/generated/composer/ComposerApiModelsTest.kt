package ai.okou.android.api.generated.composer

import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ComposerApiModelsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun prepareOmitsUnsetFlagsAndEncodesPrivateMultipartAsBooleans() {
        val request =
            PrepareChatUploadRequest(
                filename = "clip.wav",
                contentType = "audio/wav",
                size = 5242880,
            )
        val fields = """"filename":"clip.wav","contentType":"audio/wav","size":5242880"""
        assertEquals(json.parseToJsonElement("{$fields}"), json.encodeToJsonElement(request))
        assertEquals(
            json.parseToJsonElement("""{$fields,"multipart":true,"requirePrivateArtifact":true}"""),
            json.encodeToJsonElement(
                request.copy(multipart = CanonicalTrue, requirePrivateArtifact = true),
            ),
        )
    }

    @Test
    fun prepareRejectsAmbiguousStorageInstructions() {
        val response =
            """{"id":"file","filename":"clip.wav","contentType":"audio/wav","size":5242880,"url":"/clip","uploadUrl":"https://storage.example/put","uploadHeaders":{},"multipart":{"uploadId":"upload","partSize":5242880,"parts":[]}}"""
        assertThrows(SerializationException::class.java) {
            val _ = json.decodeFromString<PrepareChatUploadResult>(response)
        }
    }
}
