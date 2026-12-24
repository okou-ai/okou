plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.feature.chatlist"
    testFixtures { enable = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:auth"))
    api(project(":core:chat"))
    api(project(":core:network"))
    api(project(":core:ui"))
    api(libs.datastore.preferences.core)
    api(libs.lifecycle.viewmodel.ktx)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.vectordrawable.seekable)
    debugImplementation(libs.compose.ui.test.manifest)
    testFixturesApi(project(":core:chat"))
    testFixturesApi(testFixtures(project(":core:chat")))
    testFixturesApi(libs.coroutines.test)
    testFixturesApi(libs.junit)
    testFixturesApi(libs.serialization.json)
    testImplementation(testFixtures(project(":core:chat")))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.activity.compose)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.serialization.json)
}
