plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.feature.remotedevices"
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:network"))
    api(project(":core:ui"))
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:api-remote-devices"))
    implementation(libs.coroutines.android)
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.serialization.json)
}
