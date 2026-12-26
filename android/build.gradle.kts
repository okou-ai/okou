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
    if (!mavenCentralMirrorUrl.isNullOrBlank()) {
        tasks.withType<Test>().configureEach {
            systemProperty("robolectric.dependency.repo.url", mavenCentralMirrorUrl.trimEnd('/'))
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

// Share pure compilation, per-module lint analysis, R8 optimization, and stable Debug dex/desugar
// intermediates. Each CI job runs its own reports, tests and packaging.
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
            if (
                this !is KotlinCompilationTask<*> &&
                    this !is JavaCompile &&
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
