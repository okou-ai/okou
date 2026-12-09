package ai.okou.licenses

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

@CacheableTask
abstract class GenerateOpenSourceLicenses : DefaultTask() {
    @get:Nested abstract val runtime: ListProperty<MavenLicenseInput>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val licenses: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val bundledNotices: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val geistLicense: RegularFileProperty

    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val catalog = LicenseCatalog(licenses.get().asFile, bundledNotices.get().asFile)
        val data = catalog.generate(runtime.get(), geistLicense.get().asFile)
        outputDirectory.file("open_source_licenses.json").get().asFile.apply {
            parentFile.mkdirs()
            writeText(data)
        }
    }
}

internal class LicenseCatalog(private val licenses: File, private val bundled: File) {
    private val texts = sortedMapOf<String, String>()
    private val policy = readPolicy(licenses.resolve("policy.json"))

    fun generate(runtime: List<MavenLicenseInput>, geist: File): String {
        val modules = runtime.associateBy { it.coordinate }
        val metadata = runtime.associate { it.coordinate to metadata(it) }
        val attributions = mutableMapOf<String, Attribution>()
        val visiting = mutableSetOf<String>()
        fun resolve(input: MavenLicenseInput): Attribution {
            attributions[input.coordinate]?.let {
                return it
            }
            require(visiting.add(input.coordinate)) {
                "Maven license redirect cycle at ${input.coordinate}"
            }
            try {
                val ids = metadata.getValue(input.coordinate).licenses
                val target =
                    modules[input.redirect]?.takeIf {
                        input.archives.isEmpty() && metadata.getValue(it.coordinate).licenses == ids
                    }
                val resolved = if (target == null) attribution(input, ids) else resolve(target)
                attributions[input.coordinate] = resolved
                return resolved
            } finally {
                visiting.remove(input.coordinate)
            }
        }
        runtime.forEach(::resolve)
        fun resolvedTarget(coordinate: String, attribution: Attribution): String {
            val seen = mutableSetOf(coordinate)
            var current = coordinate
            while (true) {
                val next =
                    modules[current]?.redirect?.takeIf {
                        attributions[it] == attribution && seen.add(it)
                    } ?: return current
                current = next
            }
        }
        val records =
            runtime.map { input ->
                val info = metadata.getValue(input.coordinate)
                val attribution = attributions.getValue(input.coordinate)
                val module = input.coordinate.substringBeforeLast(':')
                val group = module.substringBefore(':')
                val artifactFamily = policy.families[module] ?: policy.families[group]
                val target = resolvedTarget(input.coordinate, attribution)
                val source = moduleOf(target)
                Record(
                    family = artifactFamily ?: source,
                    name = artifactFamily ?: metadata.getValue(target).name,
                    coordinates = listOf(input.coordinate),
                    authors = info.authors,
                    website = info.website,
                    attribution = attribution,
                )
            } +
                listOf(
                    Record(
                        family = "geist",
                        name = "Geist",
                        sources = listOf("Geist.ttf"),
                        website = "https://vercel.com/font",
                        attribution = Attribution(listOf(licenseText("OFL-1.1", geist.readText()))),
                    ),
                    Record(
                        family = "material-symbols",
                        name = "Material Symbols Outlined",
                        sources = listOf("Material Symbols Outlined"),
                        website = "https://developers.google.com/fonts/docs/material_symbols",
                        attribution = Attribution(listOf(licenseText("Apache-2.0", apacheText()))),
                    ),
                )

        val entries =
            records
                .groupBy { it.family to it.attribution }
                .values
                .map { group ->
                    val first = group.minBy { it.coordinates.firstOrNull().orEmpty() }
                    val attribution = first.attribution
                    val contentIds =
                        attribution.licenses.map { "${it.id}:${it.text}" } + attribution.notices
                    val licenseTexts = attribution.licenses.map { it.text }.distinct()
                    val copyright = licenseTexts.flatMap(::copyrightLines).distinct()
                    val coordinates = group.flatMap { it.coordinates }.distinct().sorted()
                    val versions = coordinates.map { it.substringAfterLast(':') }.distinct()
                    val names = attribution.licenses.map { it.label }.distinct()
                    val websites = group.mapNotNull { it.website }.distinct()
                    val website =
                        websites.filter { it.startsWith("https://", ignoreCase = true) }.minOrNull()
                            ?: websites.minOrNull()
                    mapOf(
                        "id" to digest((listOf(first.family) + contentIds).joinToString("\u0000")),
                        "name" to first.name,
                        "coordinates" to coordinates,
                        "sources" to first.sources,
                        "version" to versions.singleOrNull(),
                        "authors" to group.flatMap { it.authors }.distinct().sorted(),
                        "copyright" to copyright,
                        "website" to website,
                        "licenseNames" to names,
                        "licenses" to licenseTexts,
                        "notices" to attribution.notices,
                    )
                }
                .sortedWith(
                    compareBy(
                        { (it["name"] as String).lowercase(Locale.ROOT) },
                        { it["id"] as String },
                    ),
                )
        return JsonOutput.toJson(mapOf("entries" to entries, "texts" to texts)) + "\n"
    }

    private fun metadata(input: MavenLicenseInput): Metadata {
        val chain = input.poms.map(::readMavenPom)
        val (group, module, version) = input.coordinate.split(':')
        val props =
            chain.asReversed().flatMap { it.properties.entries }.associate { it.toPair() } +
                mapOf(
                    "project.groupId" to group,
                    "project.artifactId" to module,
                    "project.version" to version,
                )
        val declared = chain.firstOrNull { it.licenses.isNotEmpty() }?.licenses.orEmpty()
        require(declared.isNotEmpty()) { "${input.coordinate} does not declare a Maven license" }
        val ids =
            declared
                .map { value ->
                    val name = expandPomProperty(value, props)
                    val id = licenseId(name)
                    require(
                        id != null &&
                            (id != googleSdk || moduleOf(input.coordinate) in policy.googleSdk),
                    ) {
                        "${input.coordinate} declares an unapproved license: '$name'"
                    }
                    id
                }
                .distinct()
                .sorted()
        fun expand(value: String) = expandPomProperty(value, props)
        return Metadata(
            name = chain.first().name?.let(::expand) ?: module,
            website = chain.firstNotNullOfOrNull { it.url }?.let(::expand),
            authors =
                chain.firstOrNull { it.authors.isNotEmpty() }?.authors.orEmpty().map(::expand),
            licenses = ids,
        )
    }

    private fun attribution(input: MavenLicenseInput, ids: List<String>): Attribution {
        val archive = readArchiveNotices(input.archives)
        val notices = archive.notices.toMutableList()
        val licensed = mutableListOf<LicenseText>()
        val upstream = policy.upstreamLicenses[input.coordinate]
        val mermaidNative = input.coordinate.startsWith("build.raft.mermaid:")
        if (ids.size == 1 && archive.licenses.isNotEmpty()) {
            archive.licenses.forEach { licensed.add(licenseText(ids.single(), it)) }
        } else {
            ids.forEach { id ->
                val text =
                    when {
                        ids.size == 1 && upstream != null -> licenses.resolve(upstream).readText()
                        id == "Apache-2.0" && mermaidNative ->
                            bundled.resolve("Mermaid-Native-LICENSE.txt").readText()
                        id == "Apache-2.0" -> apacheText()
                        id == googleSdk || id == "CC0-1.0" -> licenses.resolve("$id.txt").readText()
                        else ->
                            error(
                                "${input.coordinate} needs the complete upstream $id text with its attribution",
                            )
                    }
                licensed.add(licenseText(id, text))
            }
            notices.addAll(archive.licenses)
        }
        if (mermaidNative) {
            licensed.add(
                licenseText(
                    "MIT",
                    bundled.resolve("Mermaid-Native-LICENSE-mermaid.txt").readText(),
                ),
            )
            licensed.add(
                licenseText(
                    "Unicode-3.0",
                    bundled.resolve("Mermaid-Native-LICENSE-unicode.txt").readText(),
                ),
            )
            licensed.add(
                licenseText(
                    "BSD-3-Clause",
                    licenses.resolve("Mermaid-Native-LICENSE-d3-sankey.txt").readText(),
                ),
            )
            notices.add(bundled.resolve("Mermaid-Native-NOTICE.txt").readText())
        }
        return Attribution(
            licensed.distinct().sortedWith(compareBy(LicenseText::id, LicenseText::text)),
            notices.map(::storeText).distinct().sorted(),
        )
    }

    private fun apacheText(): String = bundled.resolve("Material-Symbols-LICENSE.txt").readText()

    private fun licenseText(id: String, text: String): LicenseText =
        LicenseText(id, storeText(reflowLicense(text)))

    private fun storeText(text: String): String {
        val value = text.replace("\r\n", "\n").trim()
        val id = digest(value)
        texts[id] = value
        return id
    }

    private fun copyrightLines(id: String): List<String> =
        texts
            .getValue(id)
            .lineSequence()
            .map(String::trim)
            .filter {
                copyrightHeader.matches(it)
            }
            .toList()

    private data class Metadata(
        val name: String,
        val website: String?,
        val authors: List<String>,
        val licenses: List<String>,
    )

    private data class LicenseText(val id: String, val text: String) {
        val label
            get() = if (id == googleSdk) "Android SDK License" else id
    }

    private data class Attribution(
        val licenses: List<LicenseText>,
        val notices: List<String> = emptyList(),
    )

    private data class Record(
        val family: String,
        val name: String,
        val attribution: Attribution,
        val website: String?,
        val coordinates: List<String> = emptyList(),
        val sources: List<String> = emptyList(),
        val authors: List<String> = emptyList(),
    )
}

private const val googleSdk = "Android-SDK"
private val copyrightHeader =
    Regex("""Copyright\s+(?:(?:\(c\)|©)\s+)?\d{4}.*""", RegexOption.IGNORE_CASE)

private fun moduleOf(coordinate: String) = coordinate.substringBeforeLast(':')

private fun licenseId(name: String): String? =
    when (name.trim().lowercase(Locale.ROOT)) {
        "apache-2.0",
        "apache 2.0",
        "apache license, version 2.0",
        "the apache license, version 2.0",
        "the apache software license, version 2.0" -> "Apache-2.0"
        "mit",
        "mit license",
        "the mit license",
        "the mit license (mit)" -> "MIT"
        "bsd-2-clause",
        "2-clause bsd license" -> "BSD-2-Clause"
        "bsd-3-clause",
        "3-clause bsd license" -> "BSD-3-Clause"
        "isc",
        "isc license" -> "ISC"
        "cc0-1.0",
        "creative commons zero v1.0 universal" -> "CC0-1.0"
        "ofl-1.1",
        "sil open font license, version 1.1" -> "OFL-1.1"
        "unicode-3.0",
        "unicode license v3" -> "Unicode-3.0"
        "android software development kit license" -> googleSdk
        else -> null
    }

private data class Policy(
    val families: Map<String, String>,
    val upstreamLicenses: Map<String, String>,
    val googleSdk: Set<String>,
)

private fun readPolicy(file: File): Policy {
    val source = JsonSlurper().parse(file) as Map<*, *>
    fun strings(key: String): Map<String, String> =
        (source[key] as Map<*, *>).entries.associate { (name, value) ->
            (name as String) to (value as String)
        }
    return Policy(
        strings("families"),
        strings("upstreamLicenses"),
        (source["googleSdk"] as List<*>).map { it as String }.toSet(),
    )
}

private class ArchiveNotices {
    val licenses = mutableListOf<String>()
    val notices = mutableListOf<String>()

    fun accept(name: String, text: String) {
        if (text.isBlank()) return
        val base = name.substringAfterLast('/').uppercase(Locale.ROOT)
        if (
            base.startsWith("LICENSE") || base.startsWith("LICENCE") || base.startsWith("COPYING")
        ) {
            licenses.add(text)
        } else notices.add(text)
    }
}

private fun isNoticeFile(name: String): Boolean {
    val base = name.substringAfterLast('/').uppercase(Locale.ROOT)
    return ('/' !in name || name.startsWith("META-INF/")) &&
        (base.startsWith("LICENSE") ||
            base.startsWith("LICENCE") ||
            base.startsWith("COPYING") ||
            "NOTICE" in base)
}

private fun readArchiveNotices(files: List<File>): ArchiveNotices {
    val result = ArchiveNotices()
    val vendorNamesByText = mutableMapOf<String, MutableSet<String>>()
    for (file in files) {
        ZipFile(file).use { archive ->
            for (entry in archive.entries().asSequence().filterNot { it.isDirectory }) {
                if (isNoticeFile(entry.name)) {
                    result.accept(
                        entry.name,
                        archive.getInputStream(entry).bufferedReader().use { it.readText() },
                    )
                }
                if (
                    file.extension == "aar" &&
                        (entry.name == "classes.jar" ||
                            entry.name.startsWith("libs/") && entry.name.endsWith(".jar"))
                ) {
                    ZipInputStream(archive.getInputStream(entry)).use { jar ->
                        while (true) {
                            val item = jar.nextEntry ?: break
                            if (!item.isDirectory && isNoticeFile(item.name)) {
                                val text = jar.readBytes().toString(Charsets.UTF_8)
                                if (entry.name == "classes.jar") result.accept(item.name, text)
                                else if (text.isNotBlank()) result.notices.add(text)
                            }
                        }
                    }
                }
            }
            val index = archive.getEntry("third_party_licenses.json")
            val vendor = archive.getEntry("third_party_licenses.txt")
            require((index == null) == (vendor == null)) {
                "Incomplete Google license data in ${file.name}"
            }
            if (index != null && vendor != null) {
                val entries =
                    archive.getInputStream(index).bufferedReader().use { JsonSlurper().parse(it) }
                        as Map<*, *>
                val bytes = archive.getInputStream(vendor).use { it.readBytes() }
                for ((name, slice) in entries) {
                    val range = slice as Map<*, *>
                    val start = range["start"] as Int
                    val length = range["length"] as Int
                    require(start >= 0 && length > 0 && start <= bytes.size - length) {
                        "Invalid Google license data for $name in ${file.name}"
                    }
                    val text =
                        Charsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(bytes, start, length))
                            .toString()
                            .replace("\r\n", "\n")
                            .trim()
                    require(text.isNotEmpty()) {
                        "Invalid Google license data for $name in ${file.name}"
                    }
                    vendorNamesByText.getOrPut(text) { sortedSetOf() }.add(name as String)
                }
            }
        }
    }
    for ((text, names) in vendorNamesByText) {
        result.notices.add(names.joinToString("\n") + "\n\n" + text)
    }
    return result
}

private val paragraphBreak = Regex("\n[ \t]*\n")
private val listMarker = Regex("""(?:[\d]+[.)]|[-*])\s+.*""")

// Join hard-wrapped prose within its paragraph. Leave headings, list markers and indents intact.
internal fun reflowLicense(text: String): String =
    text.replace("\r\n", "\n").split(paragraphBreak).joinToString("\n\n") { paragraph ->
        val lines = paragraph.lines()
        val continuation = lines.drop(1)
        val indent = continuation.firstOrNull()?.takeWhile(Char::isWhitespace)
        if (
            lines.size < 2 ||
                lines.first().trim().length < 55 ||
                continuation.any { line ->
                    line.takeWhile(Char::isWhitespace) != indent ||
                        listMarker.matches(line.trimStart())
                }
        )
            paragraph
        else lines.joinToString(" ") { it.trim() }
    }

private fun digest(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()
