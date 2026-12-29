plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.settings"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:auth"))
    api(project(":core:network"))
    api(project(":core:push"))
    api(project(":core:ui"))
    api(libs.datastore.preferences.core)
    api(libs.lifecycle.viewmodel.ktx)
    api(libs.okhttp)
    implementation(project(":core:action-cards"))
    implementation(project(":core:api-settings"))
    implementation(project(":core:markdown"))
    implementation(libs.appcompat)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    debugImplementation(libs.compose.ui.test.manifest)
    testFixturesApi(libs.mockwebserver)
    testFixturesApi(libs.serialization.json)
    testFixturesApi(testFixtures(project(":core:network")))
    testFixturesImplementation(libs.junit)
    testImplementation(libs.activity.compose)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
}
