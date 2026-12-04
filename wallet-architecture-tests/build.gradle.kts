import io.github.baole.konture.plugin.KonturePlugin

plugins {
    kotlin("jvm")
    alias(identityLibs.plugins.konture)
}

// Both supported builds need one layout producer at their active root.
rootProject.pluginManager.apply(KonturePlugin::class.java)

dependencies {
    testImplementation(identityLibs.konture)
    testImplementation(identityLibs.junit)
}

tasks.test {
    // In unified-build the closest settings file belongs to the nested Identity checkout.
    workingDir = rootProject.projectDir
    maxHeapSize = "2g"
}
