import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("waltid.licensee")
    kotlin("plugin.compose")
}

val javaVersion = identityLibs.versions.java.library.get().toInt()
val preview = providers.gradleProperty("verifierPreview").map(String::toBooleanStrict).getOrElse(false)
android {
    namespace = "id.walt.verifierdemo.android"
    compileSdk = 37
    defaultConfig {
        applicationId = if (preview) "id.walt.verifierdemo.compose.test" else "id.walt.verifierdemo.compose"
        manifestPlaceholders["appLabel"] = if (preview) "Verifier Test" else "walt.id Verifier"
        minSdk = 30
        targetSdk = 37
        versionCode = providers.gradleProperty("appVersionCode").getOrElse("1").toInt()
        versionName = providers.gradleProperty("appVersionName").getOrElse("0.1.0")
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

// Only these public demo anchors belong in the app. Never copy an issuer configuration directory.
abstract class CopyDemoTrust : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val certificates: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun copyCertificates() {
        certificates.forEach { source ->
            source.copyTo(output.file(source.name).get().asFile, overwrite = true)
        }
    }
}

androidComponents.onVariants { variant ->
    val copyTrust = tasks.register<CopyDemoTrust>("copyDemoTrustFor${variant.name.replaceFirstChar { it.uppercase() }}") {
        certificates.from(
            layout.projectDirectory.file("../../../waltid-services/waltid-issuer-api2/config/trust/oss-issuer2-test-iaca.pem"),
            layout.projectDirectory.file("../../../waltid-services/waltid-openid4vp-conformance-runners/src/test/resources/certs/issuer2-demo-mdl-root-ca.pem"),
            layout.projectDirectory.file("../../waltid-verifier-demo-ios/Shared/portal2-demo-iacas.pem"),
            layout.projectDirectory.file("../../waltid-verifier-demo-ios/Shared/sandbox-test-ca.pem"),
        )
    }
    variant.sources.assets?.addGeneratedSourceDirectory(copyTrust, CopyDemoTrust::output)
}

dependencies {
    implementation(project(":waltid-applications:waltid-verifier-demo-compose:sharedUI"))
    implementation(identityLibs.androidx.activity.compose)
    constraints {
        implementation("com.google.android.gms:play-services-basement:18.12.0") {
            because("The QR scanner otherwise selects a release outside the approved Play Services versions.")
        }
    }
}
