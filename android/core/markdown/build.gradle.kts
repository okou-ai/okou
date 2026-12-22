plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.okou.android.core.markdown"
    testOptions {
        unitTests.isIncludeAndroidResources = true
        animationsDisabled = true
    }
}

dependencies {
    api(platform(libs.compose.bom))
    api(libs.compose.foundation)
    api(libs.compose.material3)
    api(libs.coroutines.core)
    api(libs.commonmark)
    api(libs.commonmarkTables)
    api(project(":core:network"))
    api(project(":core:ui"))
    implementation(libs.commonmarkFootnotes)
    implementation(libs.commonmarkStrikethrough)
    implementation(libs.commonmarkTaskListItems)
    implementation(libs.core.ktx)
    implementation(libs.htmlunitCssParser)
    implementation(libs.jsoup)
    implementation(libs.webkit)
    implementation(libs.mermaid.compose)
    implementation(libs.mermaid.layout)
    implementation(libs.ratex.android)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(testFixtures(project(":core:ui")))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.test.core.ktx)
}
