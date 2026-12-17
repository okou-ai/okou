package ai.okou.android.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenSourceLicenseCatalogTest {
    @Test
    fun projectUrlAcceptsOnlyCredentialFreeHttpsUrls() {
        assertEquals(
            "https://example.com/project",
            entry(website = "https://example.com/project").projectUrl?.toString(),
        )
        assertNull(entry(website = null).projectUrl)
        assertNull(entry(website = "http://example.com/project").projectUrl)
        assertNull(entry(website = "https://user:pass@example.com/project").projectUrl)
        assertNull(entry(website = "https://user@example.com/project").projectUrl)
        assertNull(entry(website = "javascript:alert(1)").projectUrl)
        assertNull(entry(website = "not a url").projectUrl)
    }

    @Test
    fun matchesSearchesEveryIndexedAttributionFieldCaseInsensitively() {
        val item =
            entry(
                name = "Mermaid Native",
                coordinates = listOf("build.raft.mermaid:mermaid-core-android:0.1.21"),
                sources = listOf("Geist.ttf"),
                authors = listOf("Botiverse"),
                copyright = listOf("Copyright © 1991-2026 Unicode, Inc."),
                licenseNames = listOf("Apache-2.0", "Unicode-3.0"),
            )
        assertTrue(item.matches("mermaid native"))
        assertTrue(item.matches("MERMAID-CORE-ANDROID:0.1.21"))
        assertTrue(item.matches("geist.ttf"))
        assertTrue(item.matches("botiverse"))
        assertTrue(item.matches("unicode, inc."))
        assertTrue(item.matches("unicode-3.0"))
        assertFalse(item.matches("unmatched-library"))
    }

    @Test
    fun parseRejectsInvalidEmptyDuplicateMissingLicenseAndDanglingTextCatalogs() {
        val valid =
            """
            {
              "entries": [{
                "id": "entry-1",
                "name": "Example",
                "coordinates": ["example:lib:1.0"],
                "sources": [],
                "version": "1.0",
                "authors": ["Author"],
                "copyright": ["Copyright 2026 Author"],
                "website": "https://example.com",
                "licenseNames": ["MIT"],
                "licenses": ["lic-1"],
                "notices": ["not-1"]
              }],
              "texts": {"lic-1": "MIT text", "not-1": "Notice text"}
            }
            """
                .trimIndent()
        val parsed = parseOpenSourceLicenseCatalog(valid)
        assertEquals(parsed, parseOpenSourceLicenseCatalog(valid.byteInputStream()))
        assertEquals(1, parsed.entries.size)
        assertEquals("MIT text", parsed.texts["lic-1"])

        val invalidPayloads =
            listOf(
                "not json",
                """{"entries": [], "texts": {}}""",
                """
                {
                  "entries": [
                    {"id":"dup","name":"A","coordinates":[],"sources":["s"],"version":null,"authors":[],"copyright":[],"website":null,"licenseNames":["MIT"],"licenses":["k"],"notices":[]},
                    {"id":"dup","name":"B","coordinates":[],"sources":["s"],"version":null,"authors":[],"copyright":[],"website":null,"licenseNames":["MIT"],"licenses":["k"],"notices":[]}
                  ],
                  "texts": {"k": "text"}
                }
                """,
                """
                {
                  "entries": [
                    {"id":"empty-lic","name":"A","coordinates":[],"sources":["s"],"version":null,"authors":[],"copyright":[],"website":null,"licenseNames":[],"licenses":[],"notices":[]}
                  ],
                  "texts": {}
                }
                """,
                """
                {
                  "entries": [
                    {"id":"dangling-lic","name":"A","coordinates":[],"sources":["s"],"version":null,"authors":[],"copyright":[],"website":null,"licenseNames":["MIT"],"licenses":["missing"],"notices":[]}
                  ],
                  "texts": {}
                }
                """,
                """
                {
                  "entries": [
                    {"id":"dangling-notice","name":"A","coordinates":[],"sources":["s"],"version":null,"authors":[],"copyright":[],"website":null,"licenseNames":["MIT"],"licenses":["k"],"notices":["missing"]}
                  ],
                  "texts": {"k": "text"}
                }
                """,
            )
        for (payload in invalidPayloads) {
            assertThrows(IllegalArgumentException::class.java) {
                parseOpenSourceLicenseCatalog(payload)
            }
        }
    }

    private fun entry(
        id: String = "id",
        name: String = "Example",
        coordinates: List<String> = emptyList(),
        sources: List<String> = emptyList(),
        version: String? = null,
        authors: List<String> = emptyList(),
        copyright: List<String> = emptyList(),
        website: String? = null,
        licenseNames: List<String> = listOf("MIT"),
        licenses: List<String> = listOf("lic"),
        notices: List<String> = emptyList(),
    ) =
        OpenSourceLicenseEntry(
            id = id,
            name = name,
            coordinates = coordinates,
            sources = sources,
            version = version,
            authors = authors,
            copyright = copyright,
            website = website,
            licenseNames = licenseNames,
            licenses = licenses,
            notices = notices,
        )
}
