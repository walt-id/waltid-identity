pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(providers.gradleProperty("walletStagingRepository").get()) } }
            filter { includeGroupByRegex("id\\.walt(\\..*)?") }
        }
        google()
        mavenCentral()
        maven("https://maven.waltid.dev/releases") {
            content { includeVersionByRegex("org.jetbrains.kotlinx", "kotlinx-serialization-.*", ".*-waltid-.*") }
        }
        maven("https://maven.waltid.dev/snapshots") {
            content { includeVersion("org.cose", "cose-java", "1.1.1-WALT-SNAPSHOT") }
        }
    }
}
rootProject.name = "wallet-persistence-consumer"
