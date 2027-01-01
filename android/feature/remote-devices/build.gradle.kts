plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.feature.remotedevices"
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    api(project(":core:action-cards"))
    api(project(":core:api"))
    api(project(":core:network"))
    api(project(":core:ui"))
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:api-remote-devices"))
    implementation(project(":core:workspace-cache"))
    implementation(libs.core.ktx)
    implementation(libs.datastore.preferences.core)
    implementation(libs.coroutines.android)
    implementation(libs.rustls.platform.verifier)
    implementation(libs.termlib)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:network")))
    implementation(libs.activity.compose)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.serialization.json)
}
