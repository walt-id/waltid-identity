import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("waltid.licensee")
    kotlin("plugin.compose")
}

val javaVersion = identityLibs.versions.java.library.get().toInt()
android {
    namespace = "id.walt.verifierdemo.android"
    compileSdk = 37
    defaultConfig {
        applicationId = "id.walt.verifierdemo.compose"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(javaVersion)
        targetCompatibility = JavaVersion.toVersion(javaVersion)
    }
    packaging.resources {
        excludes += setOf("META-INF/DEPENDENCIES", "META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        merges += "META-INF/LICENSE.md"
    }
    kotlin {
        compilerOptions.jvmTarget.set(JvmTarget.fromTarget(javaVersion.toString()))
    }
}

// Copy only this public test certificate. Never bundle the issuer configuration directory.
abstract class CopyDemoTrust : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val certificate: RegularFileProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copyCertificate() {
        val source = certificate.get().asFile
        source.copyTo(output.file(source.name).get().asFile, overwrite = true)
    }
}

androidComponents.onVariants { variant ->
    val copyTrust = tasks.register<CopyDemoTrust>("copyDemoTrustFor${variant.name.replaceFirstChar { it.uppercase() }}") {
        certificate.set(layout.projectDirectory.file("../../../waltid-services/waltid-issuer-api2/config/trust/oss-issuer2-test-iaca.pem"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(copyTrust, CopyDemoTrust::output)
}

dependencies {
    implementation(project(":waltid-applications:waltid-verifier-demo-compose:sharedUI"))
    implementation(identityLibs.androidx.activity.compose)
}
