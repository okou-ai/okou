package ai.okou.android.updates

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class AndroidVersionTest {
    @Test
    fun matchesCanonicalPolicyAndPublisherOrdering() {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/android-versions.json"))
                .bufferedReader()
                .use { it.readText() }
        val vectors = Json.parseToJsonElement(text).jsonObject
        for (vector in vectors.getValue("comparisons").jsonArray) {
            val item = vector.jsonObject
            val left = item.getValue("left").jsonPrimitive.content
            val right = item.getValue("right").jsonPrimitive.content
            val order = item.getValue("order").jsonPrimitive.int
            assertEquals("$left / $right", order, compareAndroidVersions(left, right))
            assertEquals("$right / $left", -order, compareAndroidVersions(right, left))
        }
        for (vector in vectors.getValue("invalid").jsonArray) {
            val version = vector.jsonPrimitive.content
            assertFalse(version, isAndroidVersion(version))
            assertNull(compareAndroidVersions(version, "1.2.3"))
            assertNull(compareAndroidVersions("1.2.3", version))
        }
    }

    @Test
    fun normalizesInstalledBuildMetadataWithoutRelaxingReleasePolicy() {
        assertEquals("0.90.1", canonicalInstalledAndroidVersion("0.90.1"))
        assertEquals("0.90.1", canonicalInstalledAndroidVersion("0.90.1+9fd9119"))
        assertEquals("0.90.1", canonicalInstalledAndroidVersion("0.90.1+9fd9119f"))
        assertEquals("0.90.1", canonicalInstalledAndroidVersion("0.90.1+${"a".repeat(40)}"))

        assertFalse(isAndroidVersion("0.90.1+9fd9119f"))
        assertNull(compareAndroidVersions("0.90.1+9fd9119f", "0.90.1"))

        for (invalid in
            listOf(
                "0.90.1-9fd9119f",
                "0.90.1+9fd911",
                "0.90.1+${"a".repeat(41)}",
                "0.90.1+9FD9119F",
                "0.90.1+build123",
                "0.90.1+",
                "${"1".repeat(25)}.0.0+${"a".repeat(40)}",
            )) {
            assertNull(invalid, canonicalInstalledAndroidVersion(invalid))
        }
    }
}
