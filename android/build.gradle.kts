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

val backendTrial = providers.environmentVariable("OKOU_BACKEND_TRIAL").orNull

subprojects {
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        compilerOptions.allWarningsAsErrors.set(true)
        if (path.startsWith(":app:") && backendTrial in listOf("default", "two")) {
            val flags = compilerOptions.freeCompilerArgs
            if (backendTrial == "two") flags.add("-Xbackend-threads=2")
            outputs.doNotCacheIf("Require real compiler work for both arms") { true }
            var start = 0L
            doFirst {
                val threads = flags.get().filter { it.startsWith("-Xbackend-threads") }
                check(
                    threads ==
                        if (backendTrial == "two") listOf("-Xbackend-threads=2") else emptyList(),
                )
                logger.lifecycle("KOTLIN_ARM $backendTrial $path $threads")
                start = System.nanoTime()
            }
            doLast {
                val ms = (System.nanoTime() - start) / 1_000_000
                logger.lifecycle("KOTLIN_TIME $backendTrial $path $ms")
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
