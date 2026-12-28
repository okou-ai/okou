import com.android.build.api.dsl.CommonExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.spotless)
}

val mavenCentralMirrorUrl = providers.environmentVariable("OKOU_MAVEN_CENTRAL_MIRROR_URL").orNull
val trimmedMavenCentralMirrorUrl = mavenCentralMirrorUrl?.trim()?.trimEnd('/').orEmpty()
val moduleUnitTestForks =
    providers.gradleProperty("okou.moduleUnitTestForks").map(String::toInt).orNull

if (moduleUnitTestForks != null) {
    require(moduleUnitTestForks >= 1) {
        "okou.moduleUnitTestForks must be at least 1, got $moduleUnitTestForks"
    }
}

// Exclude the per-run loopback mirror URL (ephemeral port and token) from Test Build Cache keys.
class RobolectricRepoUrlArgumentProvider(@get:Internal val repoUrl: String) :
    CommandLineArgumentProvider {
    override fun asArguments(): List<String> {
        if (repoUrl.isEmpty()) return emptyList()
        return listOf("-Drobolectric.dependency.repo.url=$repoUrl")
    }
}

subprojects {
    fun configureAndroidDefaults(disableResValues: Boolean) {
        extensions.configure<CommonExtension> {
            compileSdk = 37
            compileSdkMinor = 2
            buildToolsVersion = "37.0.0"
            defaultConfig.minSdk = 28
            buildFeatures.buildConfig = false
            if (disableResValues) {
                buildFeatures.resValues = false
            }
            compileOptions.sourceCompatibility = JavaVersion.VERSION_17
            compileOptions.targetCompatibility = JavaVersion.VERSION_17
            lint.warningsAsErrors = true
            lint.ignoreTestSources = true
            lint.ignoreTestFixturesSources = true
            // Upstream releases can change version suggestions without a source change.
            lint.informational += "NewerVersionAvailable"
            lint.informational += "GradleDependency"
            lint.informational += "AndroidGradlePluginVersion"
        }
        plugins.withId("org.jetbrains.kotlin.plugin.compose") {
            extensions.configure<CommonExtension> { buildFeatures.compose = true }
        }
        extensions.configure<KotlinAndroidExtension> {
            compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    plugins.withId("com.android.application") {
        configureAndroidDefaults(disableResValues = false)
    }
    plugins.withId("com.android.library") {
        configureAndroidDefaults(disableResValues = true)
    }
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        extensions.configure<KotlinJvmExtension> {
            compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        compilerOptions.allWarningsAsErrors.set(true)
    }
    val isModuleProject = project.path.startsWith(":core:") || project.path.startsWith(":feature:")
    tasks.withType<Test>().configureEach {
        jvmArgumentProviders.add(RobolectricRepoUrlArgumentProvider(trimmedMavenCentralMirrorUrl))
        if (moduleUnitTestForks != null && isModuleProject) {
            maxParallelForks = moduleUnitTestForks
        }
    }
    // Keep in-process K2 UAST lint analysis out of the heap window where debug unit-test
    // classpath resolution runs JavaResCompressionTransform on large test jars such as
    // Robolectric's nativeruntime-dist-compat; leave release lint untouched.
    tasks.configureEach {
        if (name.startsWith("lintAnalyzeDebug")) {
            for (subproject in rootProject.subprojects) {
                mustRunAfter(subproject.tasks.matching { it.name == "testDebugUnitTest" })
            }
        }
    }
}

// Share pure compilation, per-module lint analysis, R8 optimization, stable Debug dex/desugar
// intermediates, and non-app JVM test suites. Each CI job still runs app tests, reports,
// formatting checks, and packaging.
if (providers.environmentVariable("OKOU_ANDROID_CI_BUILD_CACHE").isPresent) {
    val ciCacheableDebugDexTasks =
        setOf(
            "mergeExtDexDebug",
            "mergeExtDexDebugAndroidTest",
            "mergeLibDexDebug",
            "mergeLibDexDebugAndroidTest",
            "dexBuilderDebug",
            "dexBuilderDebugAndroidTest",
            "desugarDebugFileDependencies",
            "desugarDebugAndroidTestFileDependencies",
            "generateDebugGlobalSynthetics",
            "generateDebugAndroidTestGlobalSynthetics",
        )
    allprojects {
        tasks.configureEach {
            val isCacheableModuleTest =
                this is Test &&
                    when {
                        project.path == ":checks" -> name == "test"
                        project.path.startsWith(":core:") ->
                            name == "test" || name == "testDebugUnitTest"
                        project.path.startsWith(":feature:") -> name == "testDebugUnitTest"
                        else -> false
                    }
            if (
                this !is KotlinCompilationTask<*> &&
                    this !is JavaCompile &&
                    !isCacheableModuleTest &&
                    !name.startsWith("ksp") &&
                    !name.startsWith("lintAnalyze") &&
                    !(name.startsWith("minify") && name.endsWith("WithR8")) &&
                    name !in ciCacheableDebugDexTasks
            ) {
                outputs.doNotCacheIf("Run verification and packaging on each runner") { true }
            }
        }
    }
}

spotless {
    val ktfmtVersion = libs.ktfmt.get().versionConstraint.requiredVersion
    kotlin {
        target("**/src/**/*.kt")
        targetExclude("**/build/**")
        ktfmt(ktfmtVersion).kotlinlangStyle()
    }
    kotlinGradle {
        target("*.gradle.kts", "**/build.gradle.kts")
        targetExclude("**/build/**")
        ktfmt(ktfmtVersion).kotlinlangStyle()
    }
}
