plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "ai.okou.android.core.realtime"
    androidResources { enable = false }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(project(":core:api-common"))
    api(platform(libs.compose.bom))
    api(libs.coroutines.core)
    implementation(project(":core:network"))
    implementation(libs.coroutines.android)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.serialization.json)
    implementation(libs.ably.device) {
        // Ably owns foreground realtime only; FCM is declared directly by :core:push / :app.
        exclude(group = "com.google.firebase", module = "firebase-messaging")
    }
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(project(":core:chat"))
    testImplementation(testFixtures(project(":core:network")))
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.lifecycle.runtime.testing)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
