plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.core.markdown"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    defaultConfig { minSdk = 28 }
    buildFeatures {
        compose = true
        buildConfig = false
        resValues = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        warningsAsErrors = true
        // Upstream releases can change version suggestions without a source change.
        informational += "NewerVersionAvailable"
        informational += "GradleDependency"
        informational += "AndroidGradlePluginVersion"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    api(platform(libs.compose.bom))
    api(libs.compose.foundation)
    api(libs.compose.material3)
    api(libs.coroutines.core)
    api(libs.commonmark)
    api(libs.commonmarkTables)
    api(libs.commonmarkStrikethrough)
    api(libs.commonmarkTaskListItems)
    api(project(":core:network"))
    api(project(":core:ui"))
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.jsoup)
    implementation(libs.webkit)
    implementation(libs.mermaid.compose)
    implementation(libs.mermaid.layout)
    implementation(libs.ratex.android)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
