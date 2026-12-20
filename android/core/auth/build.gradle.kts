plugins { alias(libs.plugins.android.library) }

android {
    namespace = "ai.okou.android.core.auth"
    androidResources { enable = false }
}

dependencies {
    api(libs.coroutines.core)
    api(libs.lifecycle.viewmodel.ktx)
    implementation(project(":core:network"))
    implementation(libs.clerk.api)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.serialization.json)
}
