plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.feature.playupdates"
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    api(project(":core:network"))
    api(project(":core:ui"))
    api(libs.datastore.preferences.core)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.play.services)
    implementation(libs.play.app.update)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
