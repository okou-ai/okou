plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.foryou"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:api"))
    api(project(":core:chat"))
    api(project(":core:ui"))
    api(libs.lifecycle.viewmodel.ktx)
    api(libs.serialization.json)
    implementation(libs.activity.compose)
    implementation(libs.coroutines.android)
    testFixturesApi(project(":core:api"))
    testFixturesImplementation(project(":core:ui"))
    testFixturesImplementation(libs.serialization.json)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:chat")))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
