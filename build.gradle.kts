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
    // Inline code can carry the dependency producer's source paths into our KLIBs.
    providers.environmentVariable("WALLET_KLIB_SOURCE_ROOT").orNull?.let { root ->
        require(File(root).isAbsolute && File(root).parent != null) { "Expected a dependency checkout path" }
        allprojects {
            tasks.withType<KotlinCompilationTask<*>>().configureEach {
                if (compilerOptions is KotlinJsCompilerOptions || compilerOptions is KotlinNativeCompilerOptions) {
                    compilerOptions.freeCompilerArgs.add("-Xklib-relative-path-base=$root")
                }
            }
        }
    }
    apply(from = "scripts/stage-mobile-wallet.gradle.kts")
}
