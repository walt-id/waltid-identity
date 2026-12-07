import org.jetbrains.dokka.gradle.DokkaExtension

plugins {
    id("org.jetbrains.dokka")
}

// The mobile reference includes the declarations an app encounters in wallet signatures.
// Keep one module path per artifact so links survive changes to the Gradle project hierarchy.
if (findProject("waltid-openid4vc-wallet-mobile") != null) {
    // Resolve Maven BOMs on Dokka's plugin classpath as platforms, including in this source-free aggregate.
    pluginManager.apply("jvm-ecosystem")

    val modules = listOf(
        "waltid-openid4vc-wallet-mobile",
        "waltid-openid4vc-wallet-persistence-mobile",
        "waltid-openid4vc-wallet-custody-enterprise",
        "waltid-openid4vc-wallet",
        "waltid-openid4vci-wallet",
        "waltid-openid4vp-wallet",
        "waltid-openid4vci",
        "waltid-openid4vp",
        "waltid-openid4vp-clientidprefix",
        ":waltid-libraries:waltid-did",
        ":waltid-libraries:credentials:waltid-credential-key-resolver",
        ":waltid-libraries:credentials:waltid-credential-status",
        ":waltid-libraries:credentials:waltid-digital-credentials",
        ":waltid-libraries:credentials:waltid-mdoc-credentials2",
        ":waltid-libraries:credentials:waltid-mdoc-proximity",
        ":waltid-libraries:credentials:waltid-mdoc-proximity-mobile",
        ":waltid-libraries:credentials:waltid-mdoc-reader-trust",
        ":waltid-libraries:credentials:waltid-trust-decision",
        ":waltid-libraries:crypto:waltid-cose",
        ":waltid-libraries:crypto:waltid-crypto",
        ":waltid-libraries:crypto:waltid-crypto2",
        ":waltid-libraries:crypto:waltid-jose",
        ":waltid-libraries:crypto:waltid-x509",
    ).map { project(it) } + listOfNotNull(
        findProject("waltid-openid4vc-wallet-recovery-blockstore"),
        findProject("waltid-openid4vc-wallet-recovery-keychain"),
    )

    modules.forEach { library ->
        library.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            library.pluginManager.apply("org.jetbrains.dokka")
            library.extensions.configure<DokkaExtension> { modulePath.set(library.name) }
        }
        dependencies.add("dokka", library)
    }

    dokka {
        moduleName.set("Mobile Wallet SDK")
        dokkaPublications.html {
            includes.from(rootProject.file("docs/mobile-sdk-api/kotlin.md"))
            outputDirectory.set(layout.buildDirectory.dir("dokka/html"))
            failOnWarning.set(true)
        }
    }
}
