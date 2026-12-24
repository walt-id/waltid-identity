import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    `kotlin-dsl`
}

val identityCatalog = extensions.getByType<VersionCatalogsExtension>().named("identityLibs")
val dokkaJacksonPinnedVersion = identityCatalog.findVersion("jackson-core").get().requiredVersion
val dokkaJacksonAffectedModules = listOf(
    "com.fasterxml.jackson.core:jackson-core",
    "com.fasterxml.jackson.core:jackson-databind",
)
val dokkaJacksonForcedCoordinates = dokkaJacksonAffectedModules.map { "$it:$dokkaJacksonPinnedVersion" }

configurations.configureEach {
    // Force-pin vulnerable transitive dependencies brought in by Dokka -> dokka-core.
    // Dokka 2.2.0 brings Jackson 2.15.3, which Snyk flags via:
    // SNYK-JAVA-COMFASTERXMLJACKSONCORE-15365924, -15907551, -17434790,
    // -17440366, -17440598, and -17457695. Reuse the repo-wide Jackson 2.x
    // pin (`jackson-core`) for the build-logic classpath.
    resolutionStrategy.force(*dokkaJacksonForcedCoordinates.toTypedArray())
}

dependencies {
    // Share version catalog with build logic
    implementation(files(identityLibs.javaClass.superclass.protectionDomain.codeSource.location))

    // --- Plugins here: ---

    // Kotlin
    implementation(identityLibs.kotlin.gradle.plugin)
    // Public KLib dump parser only; ABI checks remain owned by the Kotlin Gradle plugin.
    implementation(identityLibs.binary.compatibility.validator)

    // Serialization
    implementation(identityLibs.kotlin.plugin.serialization)

    // Ktor
    implementation(identityLibs.ktor.gradle.plugin)
    implementation(identityLibs.jib.gradle.plugin)

    // Publishing
    implementation(identityLibs.vanniktech.publish.plugin)
    implementation(identityLibs.petuska.npm.publish.plugin)

    // Suspend-transform
    implementation(identityLibs.loveforte.suspendtransform)

    // Buildconfig
    implementation(identityLibs.buildconfig.plugin)

    // Documentation
    implementation(identityLibs.dokka.gradle.plugin)

    // Code coverage (waltid.coverage)
    implementation(identityLibs.kover.gradle.plugin)
    // Kover 0.9.11 brings in 2.3.32, which is affected by CVE-2026-84939. Declared directly because
    // Snyk ignores dependency constraints.
    implementation(identityLibs.freemarker)

    // Gradle Shadow
    implementation(identityLibs.gradle.shadow)

    // Power-assert
    implementation(identityLibs.powerassert)

    // Dependency information
    implementation(identityLibs.benmanes.versions)
    //implementation(identityLibs.owasp.dependencycheck)
    implementation(identityLibs.dependency.license.report.gradle.plugin)
    implementation(identityLibs.licensee.gradle.plugin)
    // Shadow 9.x puts plexus-xml on the plugin classpath; Licensee's Maven model builder then
    // needs an XmlService provider visible to ServiceLoader.
    implementation(identityLibs.maven.xml)

    // Android
    implementation(identityLibs.android.gradle.plugin)

    // Persistence
    implementation(identityLibs.sqldelight.gradle.plugin)

    // X.509 certificate generation (waltid.x509)
    implementation(identityLibs.bouncycastle.pkix)

    // Tests
    implementation(identityLibs.mokkery.gradle.plugin)
    testImplementation(kotlin("test-junit"))
    testImplementation(gradleTestKit())
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("walletRoborazziVersion", identityCatalog.findVersion("roborazzi").get().requiredVersion)
}
