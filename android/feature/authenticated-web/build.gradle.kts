plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.feature.authenticatedweb"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:auth"))
    api(project(":core:ui"))
    implementation(project(":core:network"))
    implementation(libs.activity.compose)
    implementation(libs.clerk.api)
    implementation(libs.coroutines.android)
    implementation(libs.webkit)
    debugImplementation(libs.compose.ui.test.manifest)
    testFixturesApi(project(":core:auth"))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.robolectric)
}
