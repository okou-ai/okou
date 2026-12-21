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
    api(project(":core:auth"))
    api(project(":core:network"))
    api(project(":core:ui"))
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:api-remote-devices"))
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.iroh.android)
    implementation(libs.termlib)
    constraints {
        implementation(libs.jna) { because("iroh needs a 16 KB aligned JNA AAR on x86_64") }
    }
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(libs.activity.compose)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.serialization.json)
}
