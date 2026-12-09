package ai.okou.licenses

import groovy.json.JsonSlurper
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LicenseCatalogTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun groupsRedirectsWithIdenticalAttributionAndPreservesDistinctLicensesAndNotices() {
        val fixture = fixture()
        val parent = pom("parent.pom", "Apache-2.0")
        val android =
            MavenLicenseInput("example:library-android:1", null, emptyList(), listOf(parent))
        val redirect =
            MavenLicenseInput(
                "example:library:1",
                android.coordinate,
                emptyList(),
                listOf(pom("child.pom"), parent),
            )
        val bsdText = "Copyright (c) 2026 Example Authors\n\nBSD terms."
        val bsd =
            MavenLicenseInput(
                "example:protocol:1",
                null,
                listOf(archive("protocol.jar", mapOf("META-INF/example/LICENSE.txt" to bsdText))),
                listOf(pom("protocol.pom", "BSD-3-Clause")),
            )
        val notice = "Separate vendored notice."
        val alpha =
            MavenLicenseInput(
                "example:extra:1",
                null,
                listOf(archive("extra.jar", mapOf("META-INF/NOTICE.txt" to notice))),
                listOf(parent),
            )
        val modules = listOf(android, redirect, bsd, alpha)
        val data = fixture.create().generate(modules, fixture.geist)
        assertEquals(data, fixture.create().generate(modules.reversed(), fixture.geist))
        val result = parse(data)
        val standard = result.entry(android.coordinate)
        assertEquals(
            listOf(redirect.coordinate, android.coordinate).sorted(),
            standard["coordinates"],
        )
        assertEquals(standard["licenses"], result.entry(alpha.coordinate)["licenses"])
        assertEquals(listOf(notice), result.texts(result.entry(alpha.coordinate), "notices"))
        assertEquals(listOf(bsdText), result.texts(result.entry(bsd.coordinate), "licenses"))
        assertEquals(
            listOf("Copyright (c) 2026 Example Authors"),
            result.entry(bsd.coordinate)["copyright"],
        )
    }

    @Test
    fun preservesTheBundledMermaidApacheLicenseAndCopyright() {
        val fixture = fixture()
        val copyright = "Copyright 2026 Botiverse"
        val apacheText = "Mermaid Native Apache terms.\n\n$copyright"
        fixture.bundled.resolve("Mermaid-Native-LICENSE.txt").writeText(apacheText)
        fixture.bundled.resolve("Mermaid-Native-LICENSE-mermaid.txt").writeText("MIT terms.")
        fixture.bundled.resolve("Mermaid-Native-LICENSE-unicode.txt").writeText("Unicode terms.")
        fixture.bundled.resolve("Mermaid-Native-NOTICE.txt").writeText("Mermaid Native notices.")
        fixture.policy.resolve("Mermaid-Native-LICENSE-d3-sankey.txt").writeText("BSD terms.")
        val dependency =
            MavenLicenseInput(
                "build.raft.mermaid:mermaid-core-android:0.1.21",
                null,
                listOf(archive("mermaid.aar", mapOf("AndroidManifest.xml" to "<manifest />"))),
                listOf(pom("mermaid.pom", "Apache-2.0")),
            )
        val result = parse(fixture.create().generate(listOf(dependency), fixture.geist))
        val entry = result.entry(dependency.coordinate)
        assertTrue(apacheText in result.texts(entry, "licenses"))
        assertEquals(listOf(copyright), entry["copyright"])
    }

    @Test
    fun readsGoogleByteRangesAndSharesIdenticalNotices() {
        val fixture = fixture()
        val text = "Copyright © Example"
        val distinct = "Copyright © Another Author"
        val prefix = "À\n"
        val start = prefix.toByteArray().size
        val size = text.toByteArray().size
        val index =
            """
            {
              "Vendor":{"start":$start,"length":$size},
              "Companion library":{"start":$start,"length":$size},
              "Separate library":{"start":${start + size},"length":${distinct.toByteArray().size}}
            }
            """
                .trimIndent()
        val files =
            mapOf(
                "third_party_licenses.json" to index,
                "third_party_licenses.txt" to "$prefix$text${distinct}ignored",
            )
        val pom = pom("google.pom", "Android Software Development Kit License")
        val google =
            MavenLicenseInput(
                "example:sdk:1",
                null,
                listOf(archive("google.aar", files)),
                listOf(pom),
            )
        val other =
            MavenLicenseInput(
                "example:other:1",
                null,
                listOf(archive("other.aar", files)),
                listOf(pom("other.pom", "Apache-2.0")),
            )
        val result = parse(fixture.create().generate(listOf(google, other), fixture.geist))
        val entry = result.entry(google.coordinate)
        assertEquals(
            setOf("Companion library\nVendor\n\n$text", "Separate library\n\n$distinct"),
            result.texts(entry, "notices").toSet(),
        )
        assertEquals(entry["notices"], result.entry(other.coordinate)["notices"])

        val invalidIndex = """{"Vendor":{"start":$start,"length":999}}"""
        val invalid =
            google.copy(
                archives =
                    listOf(
                        archive(
                            "invalid.aar",
                            files + ("third_party_licenses.json" to invalidIndex),
                        ),
                    ),
            )
        assertThrows(IllegalArgumentException::class.java) {
            fixture.create().generate(listOf(invalid), fixture.geist)
        }
    }

    @Test
    fun rejectsUnknownMissingCopyleftAndUnapprovedSdkLicenses() {
        val fixture = fixture()
        val blocked =
            listOf(
                "",
                "Strange custom license",
                "GPL-3.0",
                "Android Software Development Kit License",
            )
        for ((index, license) in blocked.withIndex()) {
            val coordinates = "example:blocked:$index"
            val dependency =
                MavenLicenseInput(
                    coordinates,
                    null,
                    emptyList(),
                    listOf(pom("$index.pom", license)),
                )
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    fixture.create().generate(listOf(dependency), fixture.geist)
                }
            assertTrue(error.message.orEmpty().contains(coordinates))
        }
    }

    private fun fixture(): Fixture {
        val policy = files.newFolder("policy")
        policy
            .resolve("policy.json")
            .writeText(
                """{"families":{"example":"Example"},"upstreamLicenses":{},"googleSdk":["example:sdk"]}""",
            )
        policy.resolve("Android-SDK.txt").writeText("SDK terms.")
        val bundled = files.newFolder("bundled")
        bundled.resolve("Material-Symbols-LICENSE.txt").writeText("Apache terms.")
        val geist = files.newFile("Geist-LICENSE.txt").apply { writeText("Font terms.") }
        return Fixture(policy, bundled, geist)
    }

    private fun pom(file: String, license: String = ""): File =
        files.newFile(file).apply {
            val entry =
                license
                    .takeIf(String::isNotEmpty)
                    ?.let {
                        "<licenses><license><name>$it</name></license></licenses>"
                    }
                    .orEmpty()
            writeText("<project><name>Example</name>$entry</project>")
        }

    private fun archive(name: String, entries: Map<String, String>): File =
        files.newFile(name).also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((path, value) in entries) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
            }
        }

    private fun parse(json: String) = CatalogJson(JsonSlurper().parseText(json) as Map<*, *>)

    private class CatalogJson(private val value: Map<*, *>) {
        fun entry(coordinate: String): Map<*, *> =
            (value["entries"] as List<*>).filterIsInstance<Map<*, *>>().single {
                coordinate in (it["coordinates"] as List<*>)
            }

        fun texts(entry: Map<*, *>, field: String): List<*> =
            (entry[field] as List<*>).map { (value["texts"] as Map<*, *>)[it] }
    }

    private data class Fixture(val policy: File, val bundled: File, val geist: File) {
        fun create() = LicenseCatalog(policy, bundled)
    }
}
