package ai.okou.android.api.generated.updates

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdatesApiModelsTest {
    @Test
    fun publicReleaseDecodesWithAndWithoutAMinimumVersion() {
        val hash = "a".repeat(64)
        val url = "https://static.okou.io/android-updates/releases/0.13.0/$hash.apk"
        val release = AndroidUpdatesRelease("0.13.0", 24, 1234, hash, url, "Release notes")
        for (minimum in listOf(null, "0.12.0")) {
            val response =
                """
                {
                  "minimumSupportedVersion": ${Json.encodeToString(minimum)},
                  "release": {
                    "version": "0.13.0",
                    "minimumSdk": 24,
                    "size": 1234,
                    "sha256": "$hash",
                    "url": "$url",
                    "notes": "Release notes"
                  }
                }
                """
                    .trimIndent()
            assertEquals(
                AndroidUpdates(minimum, release),
                Json.decodeFromString<AndroidUpdates>(response),
            )
        }
    }
}
