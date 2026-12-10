pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        maven("https://maven.waltid.dev/releases")
        maven("https://maven.waltid.dev/snapshots") {
            content { includeModule("org.cose", "cose-java") }
        }
        mavenCentral()
        google()
    }
}
rootProject.name = "wallet-consumer"
