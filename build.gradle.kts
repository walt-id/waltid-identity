import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask
import org.jetbrains.kotlin.gradle.dsl.KotlinJsCompilerOptions
import org.jetbrains.kotlin.gradle.dsl.KotlinNativeCompilerOptions
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

plugins {
    alias(identityLibs.plugins.android.application) apply false
    alias(identityLibs.plugins.kotlin.multiplatform) apply false
    alias(identityLibs.plugins.kotlin.compose) apply false
    alias(identityLibs.plugins.compose.multiplatform) apply false
    alias(identityLibs.plugins.kotlin.serialization) apply false
    alias(identityLibs.plugins.buildconfig) apply false
    alias(identityLibs.plugins.sqldelight) apply false
    id("waltid.licensereport") apply false
    alias(identityLibs.plugins.google.services) apply false
    id("waltid.kotlin-warnings")
    id("waltid.coverage")
}

// License reporting resolves every runtime classpath and downloads every POM in the parent
// chain, so it is opt-in rather than always on:
// ./gradlew -p waltid-identity -PenableLicenseReport=true aggregateDependencyNotices --no-configuration-cache
if (providers.gradleProperty("enableLicenseReport").orNull.toBoolean()) {
    apply(plugin = "waltid.licensereport")

    subprojects {
        if (subprojects.isEmpty()) {
            apply(plugin = "waltid.licensereport")
        }
    }
}

// Report stable updates while preserving dependencies intentionally on preview tracks.
tasks.withType<DependencyUpdatesTask>().configureEach {
    checkConstraints = true
    // Cinterop commonization resolves derived artifacts, not dependency update candidates.
    filterConfigurations = Spec {
        it.attributes.getAttribute(Usage.USAGE_ATTRIBUTE)?.name != "kotlin-commonized-cinterop"
    }
    rejectPreReleases = true
}

if (providers.gradleProperty("walletStagingRepository").isPresent) {
    // Our serialization fork embeds its checkout path in inline code shared by JS and Native.
    // Read it from the pinned KLIB. The final archive scan catches any other absolute home paths.
    val version = identityLibs.kotlinx.serialization.json.get().version
    val core = dependencies.create("org.jetbrains.kotlinx:kotlinx-serialization-core-js:$version@klib")
    val klib = configurations.detachedConfiguration(core).apply {
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named("kotlin-api"))
    }.singleFile
    val paths = zipTree(klib).matching { include("**/strings.knt") }
    val checkout = Regex("""/home/[\w./-]+/kotlinx\.serialization(?=/core/commonMain/)""")
    val bases = paths.mapNotNull { checkout.find(it.readText(Charsets.ISO_8859_1))?.value }.distinct()
    allprojects {
        tasks.withType<KotlinCompilationTask<*>>().configureEach {
            if (compilerOptions is KotlinJsCompilerOptions || compilerOptions is KotlinNativeCompilerOptions) {
                compilerOptions.freeCompilerArgs.addAll(bases.map { "-Xklib-relative-path-base=$it" })
            }
        }
    }
    apply(from = "scripts/stage-mobile-wallet.gradle.kts")
}
