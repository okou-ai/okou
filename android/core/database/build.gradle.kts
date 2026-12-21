plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

android {
    namespace = "ai.okou.android.core.database"
    androidResources { enable = false }
}

room { schemaDirectory("$projectDir/schemas") }

dependencies {
    api(libs.room.runtime)
    api(libs.sqlite.bundled)
    ksp(libs.room.compiler)
}
