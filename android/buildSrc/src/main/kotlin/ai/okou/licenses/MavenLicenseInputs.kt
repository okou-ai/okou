package ai.okou.licenses

import java.io.File
import java.io.Serializable
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedArtifactResult
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.w3c.dom.Element

data class MavenLicenseInput(
    @get:Input val coordinate: String,
    @get:Input @get:Optional val redirect: String?,
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) val archives: List<File>,
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY) val poms: List<File>,
) : Serializable

// Use the same resolved graph and repositories as the APK. The generator receives only files
// and coordinate identities, so it needs neither a Gradle model nor network access at execution.
fun Project.mavenLicenseInputs(runtime: Configuration): Provider<List<MavenLicenseInput>> {
    val dependencyHandler = dependencies
    val configurationContainer = configurations
    val artifacts = runtime.incoming.artifacts
    return runtime.incoming.resolutionResult.rootComponent.zip(artifacts.resolvedArtifacts) {
        root,
        resolved ->
        val archives = resolved.groupBy { artifact ->
            artifact.id.componentIdentifier as? ModuleComponentIdentifier
                ?: throw GradleException(
                    "No Maven license metadata for runtime artifact ${artifact.id}",
                )
        }
        val components = resolveLicenseComponents(root, archives.keys)
        val query =
            dependencyHandler
                .createArtifactResolutionQuery()
                .forComponents(components.keys)
                .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java)
                .execute()
        val poms = mutableMapOf<String, File>()
        for (component in query.resolvedComponents) {
            val pom = component.getArtifacts(MavenPomArtifact::class.java).single()
            if (pom is UnresolvedArtifactResult) {
                throw GradleException(
                    "Cannot resolve the Maven POM for ${component.id}",
                    pom.failure,
                )
            }
            poms[component.id.displayName] = (pom as ResolvedArtifactResult).file
        }
        components.keys
            .sortedBy { it.displayName }
            .map { id ->
                val files =
                    mavenPomChain(id.displayName) { coordinate ->
                        poms.getOrPut(coordinate) {
                            val parent =
                                configurationContainer.detachedConfiguration(
                                    dependencyHandler.create("$coordinate@pom"),
                                )
                            parent.isTransitive = false
                            parent.singleFile
                        }
                    }
                MavenLicenseInput(
                    coordinate = id.displayName,
                    redirect = components.getValue(id)?.displayName,
                    archives =
                        archives[id].orEmpty().map { it.file }.distinct().sortedBy { it.name },
                    poms = files,
                )
            }
    }
}

private fun resolveLicenseComponents(
    root: ResolvedComponentResult,
    archiveOwners: Set<ModuleComponentIdentifier>,
): Map<ModuleComponentIdentifier, ModuleComponentIdentifier?> {
    val visited = mutableSetOf(root.id)
    val remaining = ArrayDeque<ResolvedComponentResult>().apply { add(root) }
    val components =
        archiveOwners.associateWith<_, ModuleComponentIdentifier?> { null }.toMutableMap()
    while (remaining.isNotEmpty()) {
        val component = remaining.removeFirst()
        remaining.addAll(
            component.dependencies
                .filterIsInstance<ResolvedDependencyResult>()
                .map { it.selected }
                .filter { visited.add(it.id) },
        )
        val id = component.id as? ModuleComponentIdentifier ?: continue
        val external =
            component.variants
                .mapNotNull {
                    it.externalVariant.orElse(null)?.owner as? ModuleComponentIdentifier
                }
                .distinct()
                .singleOrNull()
        if (id in archiveOwners || external != null) {
            components[id] = external
        }
    }
    return components
}

private fun mavenPomChain(coordinate: String, resolve: (String) -> File): List<File> {
    val seen = mutableSetOf<String>()
    val files = mutableListOf<File>()
    var next: String? = coordinate
    while (next != null) {
        require(seen.add(next)) { "Maven POM parent cycle at $next" }
        val file = resolve(next)
        files.add(file)
        next = readMavenPom(file).parent
    }
    return files
}

internal data class MavenPom(
    val parent: String?,
    val properties: Map<String, String>,
    val name: String?,
    val url: String?,
    val authors: List<String>,
    val licenses: List<String>,
)

internal fun readMavenPom(file: File): MavenPom {
    val xml =
        DocumentBuilderFactory.newInstance()
            .apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            }
            .newDocumentBuilder()
            .parse(file)
            .documentElement
    val props =
        xml.child("properties")?.children().orEmpty().associate {
            it.tagName to it.textContent.trim()
        }
    val parent =
        xml.child("parent")?.let { parent ->
            listOf("groupId", "artifactId", "version").joinToString(":") {
                expandPomProperty(requireNotNull(parent.value(it)), props)
            }
        }
    return MavenPom(
        parent = parent,
        properties = props,
        name = xml.value("name"),
        url = xml.value("url") ?: xml.child("scm")?.value("url"),
        authors =
            (listOfNotNull(xml.child("organization")?.value("name")) +
                    xml.child("developers")?.children().orEmpty().mapNotNull { it.value("name") })
                .distinct(),
        licenses = xml.child("licenses")?.children().orEmpty().map { it.value("name").orEmpty() },
    )
}

private val pomPropertyReference = Regex("\\$\\{([^}]+)}")

internal fun expandPomProperty(value: String, properties: Map<String, String>): String {
    var result = value
    repeat(properties.size + 1) {
        val expanded =
            pomPropertyReference.replace(result) { match ->
                properties[match.groupValues[1]] ?: match.value
            }
        if (expanded == result) return result
        result = expanded
    }
    return result
}

private fun Element.children(): List<Element> =
    (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

private fun Element.child(name: String): Element? = children().firstOrNull { it.tagName == name }

private fun Element.value(name: String): String? =
    child(name)?.textContent?.trim()?.takeIf(String::isNotEmpty)
