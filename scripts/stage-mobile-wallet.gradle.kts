import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

// Keep the rehearsal isolated from the normal stack release and from Maven Local.
val destination = file(providers.gradleProperty("walletStagingRepository").get())
val stage = tasks.register("stageMobileWallet") {
    group = "publishing"
    description = "Stage the mobile SDK, optional adapters and their library dependencies in a local Maven repository."
}

require(listOf("enableAndroidBuild", "enableIosBuild").all { providers.gradleProperty(it).orNull == "true" }) {
    "Stage on macOS with -PenableAndroidBuild=true -PenableIosBuild=true"
}

val wallets = listOf("mobile", "recovery-blockstore", "recovery-keychain", "custody-enterprise").map {
    project(":waltid-libraries:protocols:waltid-openid4vc-wallet-$it")
}

// Only configure publications for the unreleased modules during explicit staging.
// The ordinary stack publish task must not pick them up.
(wallets + project(":waltid-libraries:credentials:waltid-mdoc-proximity-mobile")).forEach { library ->
    library.pluginManager.withPlugin("waltid.mobile.base") {
        library.pluginManager.apply("waltid.publish.maven")
        val publications = library.extensions.getByType<PublishingExtension>().publications
        publications.withType(MavenPublication::class.java).configureEach {
            pom.description.set(
                "Mobile Wallet SDK alpha for evaluation. Later versions may break source, binary and stored-data " +
                    "compatibility. Upgrading may require a fresh wallet and credential reissuance."
            )
        }
    }
}

gradle.projectsEvaluated {
    val seen = mutableSetOf<Project>()
    fun includeLibrary(library: Project) {
        if (!seen.add(library)) return
        val publishing = library.extensions.getByType<PublishingExtension>()
        publishing.repositories.maven {
            name = "WalletStaging"
            url = destination.toURI()
        }
        stage.configure { dependsOn(library.tasks.named("publishAllPublicationsToWalletStagingRepository")) }

        // Include dependencies declared on intermediate production source sets.
        library.configurations.filter { config ->
            config.name in setOf("api", "implementation", "runtimeOnly") ||
                listOf("MainApi", "MainImplementation", "MainRuntimeOnly").any { config.name.endsWith(it) }
        }.forEach { config ->
            config.dependencies.withType<ProjectDependency>().forEach { includeLibrary(project(it.path)) }
        }
    }

    wallets.forEach(::includeLibrary)
}
