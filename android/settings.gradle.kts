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

include(":core:api-artifacts")

include(":core:api-banking")

include(":core:api-browser")

include(":core:api-common")

include(":core:api-connectors")

include(":core:api-mail")

include(":core:api-push")

include(":core:api-remote-devices")

include(":core:api-settings")

include(":core:api-workflows")

include(":core:auth")

include(":core:chat")

include(":core:markdown")

include(":core:media")

include(":core:network")

include(":core:push")

include(":core:realtime")

include(":core:ui")

include(":feature:artifacts")

include(":feature:banking")

include(":feature:browser")

include(":feature:connectors")

include(":feature:mail")

include(":feature:remote-devices")

include(":feature:settings")

include(":feature:updates")

include(":feature:workflows")
