import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.HostTestBuilder
import com.android.bundle.Config.BundleConfig
import com.android.bundle.Config.SplitDimension.Value as Split
import groovy.json.JsonOutput
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.artifacts.ArtifactCollection
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedArtifactResult
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.tasks.KotlinCompileTool
import org.w3c.dom.Element

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sentry.android)
}

sentry {
    ignoredBuildTypes.set(setOf("debug"))
    autoUploadProguardMapping.set(false)
    autoInstallation.enabled.set(false)
    includeDependenciesReport.set(false)
    runtimeOptimizations.enabled.set(false)
    tracingInstrumentation.enabled.set(false)
    telemetry.set(false)
}

val appVersion = rootProject.file("version.txt").readText().trim()
val androidNdkVersion = rootProject.file("ndk-version.txt").readText().trim()
val captureScenarioDir = providers.gradleProperty("okou.captureScenarioDir").orNull
val captureScenarioAnimationsEnabled =
    providers.gradleProperty("okou.captureScenarioAnimationsEnabled").orNull == "true"
val debugUnitTestForks = providers.gradleProperty("okou.debugUnitTestForks").map(String::toInt)
val debugUnitTestShardIndex =
    providers.gradleProperty("okou.debugUnitTestShardIndex").map(String::toInt)
val debugUnitTestShardCount =
    providers.gradleProperty("okou.debugUnitTestShardCount").map(String::toInt)
val appApiOrigin = providers.gradleProperty("okou.apiOrigin").getOrElse("https://api.okou.ai")
val appWebOrigin = providers.gradleProperty("okou.webOrigin").getOrElse("https://app.okou.ai")
val appClerkPublishableKey =
    providers.gradleProperty("okou.clerkPublishableKey").getOrElse("pk_live_Y2xlcmsub2tvdS5haSQ")
val releasePostHogKey = providers.environmentVariable("POSTHOG_KEY").getOrElse("")
val releaseSentryDsn = providers.environmentVariable("SENTRY_DSN_ANDROID").getOrElse("")

require(releasePostHogKey.matches(Regex("(phc_[A-Za-z0-9_-]+)?"))) {
    "POSTHOG_KEY must be a public PostHog project key"
}

require(releaseSentryDsn.matches(Regex("(https://[A-Za-z0-9]+@[A-Za-z0-9.-]+/[0-9]+)?"))) {
    "SENTRY_DSN_ANDROID must be a public HTTPS Sentry DSN"
}

for (origin in listOf(appApiOrigin, appWebOrigin)) {
    val uri = URI(origin)
    require(
        uri.scheme == "https" &&
            uri.host != null &&
            uri.userInfo == null &&
            uri.path in listOf("", "/") &&
            uri.query == null &&
            uri.fragment == null,
    ) {
        "Okou service configuration must use HTTPS origins"
    }
}

require(Regex("pk_(live|test)_[A-Za-z0-9_-]+").matches(appClerkPublishableKey)) {
    "okou.clerkPublishableKey must be a public Clerk publishable key"
}

require(appVersion.length <= 64 && Regex("[0-9]+\\.[0-9]+\\.[0-9]+").matches(appVersion)) {
    "Android version.txt must contain a stable x.y.z version"
}

require(Regex("[0-9]+\\.[0-9]+\\.[0-9]+").matches(androidNdkVersion)) {
    "Android ndk-version.txt must contain a pinned major.minor.build NDK version"
}

val ciVersionCode = providers.environmentVariable("OKOU_ANDROID_CI_VERSION_CODE")
val appVersionCode =
    providers
        .exec {
            workingDir(rootProject.projectDir)
            environment("OKOU_ANDROID_CI_VERSION_CODE", ciVersionCode.getOrElse(""))
            commandLine("bash", "scripts/version-code.sh")
        }
        .standardOutput
        .asText
        .map { it.trim().toInt() }

val gitCommitSha =
    providers
        .exec {
            workingDir(rootProject.projectDir)
            commandLine("git", "rev-parse", "HEAD")
        }
        .standardOutput
        .asText
        .map { raw ->
            val sha = raw.trim().lowercase(Locale.ROOT)
            require(Regex("[0-9a-f]{40}").matches(sha)) {
                "git rev-parse HEAD must return a 40-character hexadecimal commit SHA, got '$sha'"
            }
            sha
        }

val releaseAbis = listOf("arm64-v8a")
val allAbis = releaseAbis + listOf("armeabi-v7a", "x86_64")

android {
    namespace = "ai.okou.android"
    ndkVersion = androidNdkVersion
    defaultConfig {
        applicationId = "ai.okou.android"
        targetSdk = 37
        versionName = appVersion
        testInstrumentationRunner = "ai.okou.android.OkouTestRunner"
        testInstrumentationRunnerArguments["useTestStorageService"] = "true"
    }
    androidResources {
        // Keep the 12 app locales ("in" matches values-in; "id" drops it) plus matching
        // third-party library region configs for Chinese and Brazilian Portuguese.
        localeFilters +=
            listOf(
                "en",
                "de",
                "es",
                "fr",
                "hi",
                "in",
                "it",
                "ja",
                "ko",
                "pt",
                "pt-rBR",
                "b+zh+Hans",
                "b+zh+Hant",
                "zh-rCN",
                "zh-rTW",
                "zh-rHK",
            )
    }
    // A workspace can select a language that is absent from the device preferences.
    bundle.language.enableSplit = false
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            ndk { abiFilters += allAbis }
        }
        release {
            isProfileable = providers.gradleProperty("okouProfileable").orNull == "true"
            optimization { enable = true }
            ndk { abiFilters += releaseAbis }
        }
        create("play") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            ndk { abiFilters += allAbis }
        }
    }
    for (name in listOf("debug", "release")) {
        sourceSets[name].apply {
            kotlin.directories.add("src/apk/kotlin")
            res.directories.add("src/apk/res")
        }
    }
    testBuildType = "debug"
    // The app's Robolectric suite uses the APK-specific TestOkouApplication.
    sourceSets["test"].kotlin.directories.remove("src/test/kotlin")
    sourceSets["test"].resources.directories.remove("src/test/resources")
    for (name in listOf("testDebug", "testRelease")) {
        sourceSets.maybeCreate(name).apply {
            kotlin.directories.addAll(listOf("src/test/kotlin", "src/sharedTest/kotlin"))
            resources.directories.add("src/test/resources")
        }
    }
    sourceSets["androidTest"].kotlin.directories.add("src/sharedTest/kotlin")
    captureScenarioDir?.let { value ->
        val directory = file(value).canonicalFile
        val allowed = rootProject.file("capture").canonicalFile.toPath()
        require(directory.toPath().startsWith(allowed) && directory.toPath() != allowed) {
            "Capture scenario must be inside android/capture/"
        }
        require(directory.resolve("src").isDirectory) { "Capture scenario has no src directory" }
        sourceSets["androidTest"].kotlin.directories.add(directory.resolve("src").absolutePath)
    }
    lint {
        // Debug lint checks all Android modules with warningsAsErrors = true; avoid duplicating
        // fatal-only release lint during assembleRelease so PR and publishing builds stay fast
        // and identical.
        checkReleaseBuilds = false
        // Only Debug and Play include x86_64. The website APK is arm64-only.
        informational += "ChromeOsAbiSupport"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = captureScenarioDir == null || !captureScenarioAnimationsEnabled
        managedDevices {
            localDevices.create("pixel2Api35") {
                device = "Pixel 2"
                apiLevel = 35
                systemImageSource = "aosp"
                require64Bit = true
            }
        }
    }
}

val shardIndex = debugUnitTestShardIndex.orNull
val shardCount = debugUnitTestShardCount.orNull

if (shardIndex != null || shardCount != null) {
    require(
        shardIndex != null &&
            shardCount != null &&
            shardCount > 0 &&
            shardIndex in 0 until shardCount,
    ) {
        "Set okou.debugUnitTestShardIndex to a zero-based index within okou.debugUnitTestShardCount"
    }
    val unitTestRoot = file("src/test/kotlin")
    val unitTestPaths =
        unitTestRoot
            .walkTopDown()
            .filter { it.isFile && it.name.endsWith("Test.kt") }
            .map { it.relativeTo(unitTestRoot).invariantSeparatorsPath }
            .sorted()
            .toList()
    require(unitTestPaths.isNotEmpty()) { "No *Test.kt files found under $unitTestRoot" }
    val weightsFile = file("unit-test-shard-weights.properties")
    require(weightsFile.isFile) { "Missing shard weights file: $weightsFile" }
    val weightPattern = Regex("[0-9]+(\\.[0-9])?")
    val weightsDecis = mutableMapOf<String, Long>()
    weightsFile.readLines().forEachIndexed { idx, rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        val eq = line.indexOf('=')
        require(eq > 0) {
            "${weightsFile.name}:${idx + 1}: expected 'path=seconds' entry, got '$line'"
        }
        val path = line.substring(0, eq).trim()
        val rawWeight = line.substring(eq + 1).trim()
        require(path.endsWith("Test.kt") && '\\' !in path && !path.startsWith("/")) {
            "${weightsFile.name}:${idx + 1}: invalid *Test.kt relative path '$path'"
        }
        require(path !in weightsDecis) {
            "${weightsFile.name}:${idx + 1}: duplicate weight for '$path'"
        }
        require(weightPattern.matches(rawWeight)) {
            "${weightsFile.name}:${idx + 1}: invalid weight '$rawWeight' for '$path'"
        }
        val dot = rawWeight.indexOf('.')
        val decis =
            if (dot < 0) {
                rawWeight.toLong() * 10L
            } else {
                val whole = rawWeight.substring(0, dot).toLong()
                val tenth = rawWeight.substring(dot + 1).toLong()
                whole * 10L + tenth
            }
        require(decis > 0L) { "${weightsFile.name}:${idx + 1}: weight must be positive" }
        weightsDecis[path] = decis
    }
    val defaultWeightDecis = 15L
    val ordered =
        unitTestPaths.sortedWith(
            compareByDescending<String> { weightsDecis[it] ?: defaultWeightDecis }.thenBy { it },
        )
    val shardLoads = LongArray(shardCount)
    val shardCounts = IntArray(shardCount)
    val excludedUnitTestPaths = mutableListOf<String>()
    for (path in ordered) {
        var target = 0
        for (i in 1 until shardCount) {
            if (shardLoads[i] < shardLoads[target]) target = i
        }
        shardLoads[target] += weightsDecis[path] ?: defaultWeightDecis
        shardCounts[target]++
        if (target != shardIndex) excludedUnitTestPaths += path
    }
    require(shardCounts.all { it > 0 }) {
        "Shard count $shardCount leaves an empty :app unit-test shard"
    }
    tasks.withType<KotlinCompileTool>().configureEach {
        if (name == "compileDebugUnitTestKotlin") {
            exclude(excludedUnitTestPaths)
        }
    }
}

tasks.withType<Test>().configureEach {
    if (name == "testDebugUnitTest") {
        val forks = debugUnitTestForks.getOrElse(1)
        require(forks > 0) { "okou.debugUnitTestForks must be positive, got $forks" }
        maxParallelForks = forks
    }
}

// Keep version and Git metadata out of Kotlin sources so compilation survives release bumps.
@CacheableTask
abstract class GenerateAppBuildConfig : DefaultTask() {
    @get:Input abstract val debuggable: Property<Boolean>
    @get:Input abstract val applicationId: Property<String>
    @get:Input abstract val apiOrigin: Property<String>
    @get:Input abstract val webOrigin: Property<String>
    @get:Input abstract val clerkPublishableKey: Property<String>
    @get:Input abstract val postHogKey: Property<String>
    @get:Input abstract val sentryDsn: Property<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val source = outputDirectory.file("ai/okou/android/BuildConfig.kt").get().asFile
        source.parentFile.mkdirs()
        source.writeText(
            """
            package ai.okou.android

            public object BuildConfig {
                public const val DEBUG: Boolean = ${debuggable.get()}
                public const val APPLICATION_ID: String = "${applicationId.get()}"
                public const val API_ORIGIN: String = "${apiOrigin.get()}"
                public const val WEB_ORIGIN: String = "${webOrigin.get()}"
                public const val CLERK_PUBLISHABLE_KEY: String = "${clerkPublishableKey.get()}"
                public const val POSTHOG_KEY: String = "${postHogKey.get()}"
                public const val SENTRY_DSN: String = "${sentryDsn.get()}"
            }
            """
                .trimIndent() + "\n",
        )
    }
}

@CacheableTask
abstract class GenerateBuildCommitSha : DefaultTask() {
    @get:Input abstract val commitSha: Property<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val asset = outputDirectory.file("build_commit_sha.txt").get().asFile
        asset.parentFile.mkdirs()
        asset.writeText("${commitSha.get()}\n")
    }
}

@CacheableTask
abstract class GenerateOpenSourceLicenses : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val scriptFile: RegularFileProperty

    @get:Input abstract val runtimeMetadata: Property<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val runtimeArchives: ConfigurableFileCollection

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
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun generate() {
        val archivePaths = mutableMapOf<String, String>()
        for (file in runtimeArchives.files) {
            val key = archiveKey(file)
            check(archivePaths.putIfAbsent(key, file.absolutePath) == null) {
                "Duplicate runtime license archive key $key"
            }
        }
        val request = temporaryDir.resolve("license-request.json")
        request.writeText(
            JsonOutput.toJson(
                mapOf(
                    "runtime" to JsonOutput.unescaped(runtimeMetadata.get()),
                    "archivePaths" to archivePaths,
                    "licensesDir" to licenses.get().asFile.absolutePath,
                    "bundledNoticesDir" to bundledNotices.get().asFile.absolutePath,
                    "geistLicenseFile" to geistLicense.get().asFile.absolutePath,
                    "outputFile" to
                        outputDirectory.file("open_source_licenses.json").get().asFile.absolutePath,
                ),
            ),
        )
        execOperations.exec {
            commandLine("python3", scriptFile.get().asFile.absolutePath, request.absolutePath)
        }
    }

    companion object {
        // Gradle's Maven cache uses a content hash as the archive's parent directory.
        // This distinguishes same-named artifacts without making the cache key machine-specific.
        fun archiveKey(file: File) = "${file.parentFile.name}/${file.name}"
    }
}

// A scalar input avoids walking the resolved graph while Gradle discovers task dependencies.
// Keep the original POM bytes so the Python parser honors their declared XML encoding.
fun Project.mavenLicenseMetadata(
    root: Provider<ResolvedComponentResult>,
    artifacts: ArtifactCollection,
): Provider<String> {
    val dependencyHandler = dependencies
    val configurationContainer = configurations
    return root.zip(artifacts.resolvedArtifacts) { component, resolved ->
        val archives =
            resolved
                .filterNot { it.id.componentIdentifier is ProjectComponentIdentifier }
                .groupBy { artifact ->
                    artifact.id.componentIdentifier as? ModuleComponentIdentifier
                        ?: throw GradleException(
                            "No Maven license metadata for runtime artifact ${artifact.id}",
                        )
                }
        val components = resolveLicenseComponents(component, archives.keys)
        val query =
            dependencyHandler
                .createArtifactResolutionQuery()
                .forComponents(components.keys)
                .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java)
                .execute()
        val pomFiles = mutableMapOf<String, File>()
        for (result in query.resolvedComponents) {
            val pom = result.getArtifacts(MavenPomArtifact::class.java).single()
            if (pom is UnresolvedArtifactResult) {
                throw GradleException("Cannot resolve the Maven POM for ${result.id}", pom.failure)
            }
            pomFiles[result.id.displayName] = (pom as ResolvedArtifactResult).file
        }
        val parser =
            DocumentBuilderFactory.newInstance()
                .apply {
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                    setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                }
                .newDocumentBuilder()
        val poms = sortedMapOf<String, String>()
        val parents = mutableMapOf<String, String?>()
        val modules =
            components.keys
                .sortedBy { it.displayName }
                .map { id ->
                    val chain = linkedSetOf<String>()
                    var next: String? = id.displayName
                    while (next != null) {
                        val coordinate = next
                        require(chain.add(coordinate)) { "Maven POM parent cycle at $coordinate" }
                        if (coordinate !in parents) {
                            val file =
                                pomFiles[coordinate]
                                    ?: configurationContainer
                                        .detachedConfiguration(
                                            dependencyHandler.create("$coordinate@pom"),
                                        )
                                        .apply { isTransitive = false }
                                        .singleFile
                            val bytes = file.readBytes()
                            poms[coordinate] = Base64.getEncoder().encodeToString(bytes)
                            parents[coordinate] =
                                pomParent(parser.parse(bytes.inputStream()).documentElement)
                        }
                        next = parents.getValue(coordinate)
                    }
                    mapOf(
                        "coordinate" to id.displayName,
                        "redirect" to components.getValue(id)?.displayName,
                        "archiveKeys" to
                            archives[id]
                                .orEmpty()
                                .map { it.file }
                                .distinct()
                                .sortedWith(
                                    compareBy({ it.name }, GenerateOpenSourceLicenses::archiveKey),
                                )
                                .map(GenerateOpenSourceLicenses::archiveKey),
                        "pomChain" to chain.toList(),
                    )
                }
        JsonOutput.toJson(mapOf("modules" to modules, "poms" to poms))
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
                .mapNotNull { it.externalVariant.orElse(null)?.owner as? ModuleComponentIdentifier }
                .distinct()
                .singleOrNull()
        if (id in archiveOwners || external != null) {
            components[id] = external
        }
    }
    return components
}

private fun pomParent(pom: Element): String? {
    fun Element.children() =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
    fun Element.child(name: String) = children().firstOrNull { it.tagName == name }

    val parent = pom.child("parent") ?: return null
    val properties =
        pom.child("properties")?.children().orEmpty().associate {
            it.tagName to it.textContent.trim()
        }
    val reference = Regex("\\$\\{([^}]+)}")
    return listOf("groupId", "artifactId", "version").joinToString(":") { name ->
        var value =
            requireNotNull(parent.child(name)?.textContent?.trim()?.takeIf(String::isNotEmpty))
        repeat(properties.size + 1) {
            val expanded = reference.replace(value) { properties[it.groupValues[1]] ?: it.value }
            if (expanded == value) return@joinToString value
            value = expanded
        }
        value
    }
}

@CacheableTask
abstract class BuildAndroidNode : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val script: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val ndkProperties: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:Input abstract val abis: ListProperty<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun build() {
        execOperations.exec {
            commandLine(
                "python3",
                script.get().asFile,
                ndkProperties.get().asFile.parentFile,
                outputDirectory.get().asFile,
            )
            args(abis.get())
        }
    }
}

abstract class CheckPlayBundleSplits : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val bundle: RegularFileProperty

    @TaskAction
    fun verify() {
        val config =
            ZipFile(bundle.get().asFile).use { archive ->
                val entry =
                    checkNotNull(archive.getEntry("BundleConfig.pb")) { "Missing BundleConfig.pb" }
                archive.getInputStream(entry).use { BundleConfig.parseFrom(it) }
            }
        val disabled =
            config.optimizations.splitsConfig.splitDimensionList
                .filter { it.negate }
                .map { it.value }
        check(
            Split.LANGUAGE in disabled &&
                Split.ABI !in disabled &&
                Split.SCREEN_DENSITY !in disabled,
        ) {
            "Expected all languages together with ABI and density splits enabled. Disabled splits: $disabled"
        }
    }
}

androidComponents.beforeVariants(androidComponents.selector().withBuildType("play")) { variant ->
    variant.hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE).apply {
        enable = true
        includeAndroidResources = false
    }
}

androidComponents.onVariants { variant ->
    variant.outputs.forEach { it.versionCode.set(appVersionCode) }
    if (variant.buildType == "play") {
        val checkSplits = tasks.register<CheckPlayBundleSplits>("checkPlayBundleSplits")
        variant.artifacts
            .use(checkSplits)
            .wiredWith(CheckPlayBundleSplits::bundle)
            .toListenTo(SingleArtifact.BUNDLE)
    }
    // The shared publishing builder consumes this unsigned APK filename.
    if (variant.buildType == "release") {
        variant.outputs.single().outputFileName.set("app-release.apk")
        // Compress DEX and native libraries only for direct-distribution APKs.
        variant.packaging.dex.useLegacyPackaging.set(true)
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
    val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
    val jniLibs = checkNotNull(variant.sources.jniLibs)
    val architectures = if (variant.buildType == "release") releaseAbis else allAbis
    val prepared = providers.gradleProperty("okouNodeJniDir").orNull
    if (prepared != null) {
        // The Android PR workflow builds once per ABI for all device shards.
        architectures.forEach { abi ->
            require(file("$prepared/$abi/libokou_node_android.so").isFile) {
                "Missing native transport for $abi"
            }
        }
        jniLibs.addStaticSourceDirectory(prepared)
    } else {
        val ndk = androidComponents.sdkComponents.ndkDirectory
        val buildNode =
            tasks.register<BuildAndroidNode>("build${variantName}Node") {
                script.set(rootProject.layout.projectDirectory.file("scripts/build-node.py"))
                ndkProperties.set(ndk.map { it.file("source.properties") })
                rustSources.from(
                    rootProject.file("../rust-toolchain.toml"),
                    rootProject.fileTree("../crates") {
                        include("Cargo.toml", "Cargo.lock")
                        for (crate in listOf("ably-subscriber", "okou-node", "okou-node-android")) {
                            include("$crate/Cargo.toml", "$crate/build.rs", "$crate/src/**")
                        }
                    },
                )
                abis.set(architectures)
                outputDirectory.set(layout.buildDirectory.dir("generated/node/${variant.name}"))
            }
        jniLibs.addGeneratedSourceDirectory(buildNode) { it.outputDirectory }
    }
    val generateAppBuildConfig =
        tasks.register<GenerateAppBuildConfig>("generate${variantName}AppBuildConfig") {
            debuggable.set(variant.debuggable)
            applicationId.set(variant.applicationId)
            // Public client configuration, matching iOS. Keep secrets out of the APK.
            apiOrigin.set(appApiOrigin)
            webOrigin.set(appWebOrigin)
            clerkPublishableKey.set(appClerkPublishableKey)
            postHogKey.set(if (variant.debuggable) "" else releasePostHogKey)
            sentryDsn.set(if (variant.debuggable) "" else releaseSentryDsn)
        }
    checkNotNull(variant.sources.kotlin).addGeneratedSourceDirectory(generateAppBuildConfig) {
        it.outputDirectory
    }
    val generateBuildCommitSha =
        tasks.register<GenerateBuildCommitSha>("generate${variantName}BuildCommitSha") {
            commitSha.set(gitCommitSha)
        }
    checkNotNull(variant.sources.assets).addGeneratedSourceDirectory(generateBuildCommitSha) {
        it.outputDirectory
    }
    val runtime = variant.runtimeConfiguration.incoming
    val licenseArtifacts =
        runtime.artifactView { componentFilter { it !is ProjectComponentIdentifier } }.artifacts
    val licenseMetadata =
        mavenLicenseMetadata(runtime.resolutionResult.rootComponent, licenseArtifacts)
    val generateOpenSourceLicenses =
        tasks.register<GenerateOpenSourceLicenses>("generate${variantName}OpenSourceLicenses") {
            scriptFile.set(
                rootProject.layout.projectDirectory.file(
                    "scripts/generate-open-source-licenses.py",
                ),
            )
            runtimeMetadata.set(licenseMetadata)
            runtimeArchives.from(licenseArtifacts.artifactFiles)
            licenses.set(rootProject.layout.projectDirectory.dir("gradle/licenses"))
            bundledNotices.set(layout.projectDirectory.dir("src/main/assets/licenses"))
            geistLicense.set(
                layout.projectDirectory.file("../../ios/Okou/Resources/Fonts/Geist-LICENSE.txt"),
            )
            outputDirectory.set(layout.buildDirectory.dir("generated/licenses/${variant.name}"))
        }
    variant.sources.assets?.addGeneratedSourceDirectory(generateOpenSourceLicenses) {
        it.outputDirectory
    }
    val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val applicationId = variant.applicationId
    val buildType = checkNotNull(variant.buildType)
    runtime.afterResolve {
        val modules =
            resolutionResult.allComponents.mapNotNull {
                (it.id as? ProjectComponentIdentifier)?.projectPath
            }
        if (buildType == "play") {
            check(":feature:banking" !in modules && ":core:api-banking" !in modules) {
                "Play must not include native banking dependencies"
            }
        }
        val apkUpdates = setOf(":feature:updates", ":core:api-updates")
        val playUpdates = setOf(":feature:play-updates")
        val updateModules = modules.intersect(apkUpdates + playUpdates)
        val expected = if (buildType == "play") playUpdates else apkUpdates
        check(updateModules == expected) {
            "Expected only $expected on the $buildType runtime classpath, found $updateModules"
        }
    }
    val audit =
        tasks.register<Exec>("check${variantName}AuthenticationManifest") {
            val script = project.file("../scripts/check-auth-manifest.py")
            inputs.file(script)
            inputs.file(manifest)
            inputs.property("buildType", buildType)
            commandLine("python3", script.absolutePath)
            argumentProviders.add(
                CommandLineArgumentProvider {
                    listOf(manifest.get().asFile.absolutePath, applicationId.get(), buildType)
                },
            )
        }
    tasks
        .matching { it.name == "assemble$variantName" || it.name == "bundle$variantName" }
        .configureEach { dependsOn(audit) }
    if (variant.buildType == "debug") {
        // Keep in-process K2 UAST lint analysis out of the heap window where Zipflinger allocates
        // humongous dex buffers during debug APK packaging; leave release-smoke parallel.
        val packageTask = tasks.matching { it.name == "package$variantName" }
        tasks
            .matching { it.name.startsWith("lintAnalyze$variantName") }
            .configureEach {
                mustRunAfter(packageTask)
            }
    }
}

dependencies {
    implementation(libs.sentry.android.core)
    implementation(libs.appcompat)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.coil.svg)
    implementation(libs.coil.video)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.foundation)
    implementation(libs.vectordrawable.seekable)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.serialization.json)
    implementation(project(":core:action-cards"))
    implementation(project(":core:api"))
    implementation(project(":core:auth"))
    implementation(project(":core:chat"))
    implementation(project(":core:chat-cache"))
    implementation(project(":core:markdown"))
    implementation(project(":core:media"))
    implementation(project(":core:push"))
    implementation(project(":core:realtime"))
    implementation(project(":core:ui"))
    implementation(project(":feature:account"))
    implementation(project(":feature:artifacts"))
    implementation(project(":feature:authenticated-web"))
    implementation(project(":feature:browser"))
    implementation(project(":feature:chat-list"))
    implementation(project(":feature:composer"))
    implementation(project(":feature:connectors"))
    implementation(project(":feature:conversation"))
    implementation(project(":feature:for-you"))
    implementation(project(":feature:home-screen"))
    implementation(project(":feature:mail"))
    implementation(project(":feature:remote-devices"))
    implementation(project(":feature:settings"))
    debugImplementation(project(":feature:updates"))
    releaseImplementation(project(":feature:updates"))
    add("playImplementation", project(":feature:play-updates"))
    implementation(project(":feature:workflows"))
    implementation(project(":feature:workspace-selection"))
    implementation(libs.datastore.preferences.core)
    testImplementation(project(":core:api-artifacts"))
    testImplementation(testFixtures(project(":core:chat")))
    testImplementation(libs.junit)
    for (testConfig in listOf("testDebugImplementation", "testReleaseImplementation")) {
        add(testConfig, testFixtures(project(":core:chat-cache")))
        add(testConfig, testFixtures(project(":core:media")))
        add(testConfig, testFixtures(project(":core:network")))
        add(testConfig, testFixtures(project(":core:ui")))
        add(testConfig, testFixtures(project(":feature:artifacts")))
        add(testConfig, testFixtures(project(":feature:authenticated-web")))
        add(testConfig, testFixtures(project(":feature:chat-list")))
        add(testConfig, testFixtures(project(":feature:composer")))
        add(testConfig, testFixtures(project(":feature:connectors")))
        add(testConfig, testFixtures(project(":feature:conversation")))
        add(testConfig, testFixtures(project(":feature:for-you")))
        add(testConfig, testFixtures(project(":feature:home-screen")))
        add(testConfig, testFixtures(project(":feature:settings")))
        add(testConfig, testFixtures(project(":feature:updates")))
        add(testConfig, libs.androidx.pdf.document.service)
        add(testConfig, libs.browser)
        add(testConfig, libs.clerk.ui)
        add(testConfig, libs.play.services.base)
        add(testConfig, libs.coroutines.test)
        add(testConfig, libs.mockwebserver)
        add(testConfig, libs.okhttp.tls)
        add(testConfig, libs.robolectric)
        // The same SQLite release with host-native libraries for Robolectric's JVM.
        add(testConfig, libs.sqlite.host)
        add(testConfig, libs.compose.ui.test)
        add(testConfig, libs.lifecycle.runtime.testing)
    }
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(testFixtures(project(":core:chat")))
    androidTestImplementation(testFixtures(project(":core:network")))
    androidTestImplementation(testFixtures(project(":feature:composer")))
    androidTestImplementation(libs.androidx.pdf.document.service)
    androidTestImplementation(libs.test.core.ktx)
    androidTestImplementation(libs.test.ext.junit)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.uiautomator)
    androidTestImplementation(libs.test.storage)
    androidTestImplementation(libs.mockwebserver)
    androidTestImplementation(libs.okhttp.tls)
    androidTestCompileOnly(libs.errorprone.annotations)
    androidTestCompileOnly(libs.animal.sniffer.annotations)
    androidTestUtil(libs.test.services)
}

tasks.register("printRetraceClasspath") {
    doLast {
        println(
            File(
                com.android.tools.r8.retrace.Retrace::class
                    .java
                    .protectionDomain
                    .codeSource
                    .location
                    .toURI(),
            ),
        )
    }
}
