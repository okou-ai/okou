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

subprojects {
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        compilerOptions.allWarningsAsErrors.set(true)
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

// Share compilation work only. Each CI job must run its own checks and produce its own artifacts.
if (providers.environmentVariable("OKOU_ANDROID_CI_BUILD_CACHE").isPresent) {
    allprojects {
        tasks.configureEach {
            if (
                this !is KotlinCompilationTask<*> && this !is JavaCompile && !name.startsWith("ksp")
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
