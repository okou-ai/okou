plugins { alias(libs.plugins.android.library) }

android {
    namespace = "ai.okou.android.feature.workspaceselection"
    androidResources { enable = false }
}

dependencies {
    api(project(":core:auth"))
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
}
