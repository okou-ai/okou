plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.core.ui"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

@CacheableTask
abstract class PrepareBrandFonts : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val sourceFiles: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @get:Inject abstract val fileSystem: FileSystemOperations

    @TaskAction
    fun prepare() {
        fileSystem.sync {
            from(sourceFiles)
            into(outputDirectory.dir("font"))
            rename {
                when (it) {
                    "Geist.ttf" -> "geist.ttf"
                    "GeistMono.ttf" -> "geist_mono.ttf"
                    else -> it
                }
            }
        }
    }
}

val generateBrandFonts =
    tasks.register<PrepareBrandFonts>("generateBrandFonts") {
        sourceFiles.from(
            rootProject.file("../ios/Okou/Resources/Fonts/Geist.ttf"),
            rootProject.file("../ios/Okou/Resources/Fonts/GeistMono.ttf"),
        )
        outputDirectory.set(layout.buildDirectory.dir("generated/brand/res"))
    }

androidComponents.onVariants { variant ->
    variant.sources.res?.addGeneratedSourceDirectory(generateBrandFonts) { it.outputDirectory }
}

dependencies {
    api(platform(libs.compose.bom))
    api(libs.compose.foundation)
    api(libs.compose.material3)
    api(libs.lifecycle.runtime.compose)
    api(libs.navigation3.runtime)
    api(libs.navigation3.ui)
    api(libs.coroutines.core)
    api(libs.okhttp)
    implementation(libs.activity.compose)
    implementation(libs.browser)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    debugImplementation(libs.compose.ui.test.manifest)
    testFixturesImplementation(libs.core.ktx)
    testFixturesImplementation(libs.robolectric)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.test.core.ktx)
}
