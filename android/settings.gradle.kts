pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository { maven("https://maven.artifacts.botiverse.dev") }
            filter { includeGroup("build.raft.mermaid") }
        }
    }
}

rootProject.name = "OkouAndroid"

include(":app")

include(":checks")

include(":core:database")

include(":core:api")

include(":core:auth")

include(":core:markdown")

include(":core:media")

include(":core:network")

include(":core:push")

include(":core:ui")

include(":feature:artifacts")

include(":feature:connectors")

include(":feature:settings")

include(":feature:workflows")
