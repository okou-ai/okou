plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.feature.workspaceselection"
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:auth"))
    api(project(":core:ui"))
    implementation(project(":core:media"))
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.coil.network.okhttp)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
}
