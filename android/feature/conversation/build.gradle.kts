plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.conversation"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:action-cards"))
    api(project(":core:api"))
    api(project(":core:auth"))
    api(project(":core:chat"))
    api(project(":core:markdown"))
    api(project(":core:media"))
    api(project(":core:network"))
    api(project(":core:realtime"))
    api(project(":core:ui"))
    api(libs.datastore.preferences.core)
    api(libs.lifecycle.viewmodel.ktx)
    api(libs.okhttp)
    api(libs.serialization.json)
    implementation(libs.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    debugImplementation(libs.compose.ui.test.manifest)
    testFixturesApi(project(":core:api"))
    testFixturesApi(project(":core:auth"))
    testFixturesApi(project(":core:chat"))
    testFixturesApi(testFixtures(project(":core:chat")))
    testFixturesApi(project(":core:network"))
    testFixturesApi(project(":core:ui"))
    testFixturesApi(libs.coroutines.test)
    testFixturesApi(libs.junit)
    testFixturesApi(libs.serialization.json)
    testFixturesImplementation(libs.coroutines.core)
    testFixturesImplementation(libs.lifecycle.viewmodel.ktx)
    testImplementation(testFixtures(project(":core:chat")))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.activity.compose)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.lifecycle.runtime.testing)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.serialization.json)
    testImplementation(libs.test.core.ktx)
}
