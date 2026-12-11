plugins {
    id("waltid.jvm.library")
    id("waltid.publish.maven")
}

group = "id.walt.crypto"

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(project(":waltid-libraries:waltid-library-commons"))
    testImplementation(kotlin("test"))
    testImplementation(identityLibs.junit.jupiter.api)
    testImplementation(identityLibs.mockk)

    testImplementation(identityLibs.kotlinx.coroutines.test)
    testRuntimeOnly(identityLibs.ktor.client.cio)

    // walt.id
    api(project(":waltid-libraries:crypto:waltid-crypto"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto2"))

    // JSON
    implementation(identityLibs.kotlinx.serialization.json)

    // Coroutines
    implementation(identityLibs.kotlinx.coroutines.core)
    implementation(identityLibs.kotlinx.coroutines.reactor)

    // Azure Identity (for Managed Identity authentication)
    // 1.19.0-beta.2 pulled Netty 4.1.130 (multiple CVEs); 1.18.3 pulls 4.1.132 (partially fixed).
    // Remaining CVEs (netty-codec/dns/http/http2 ≥4.1.133, jackson-core ≥2.18.6) are force-pinned below.
    implementation(identityLibs.azure.identity)

    // Azure Key Vault Keys (for cryptographic operations)
    implementation(identityLibs.azure.keyvault.keys)

    // JOSE
    implementation(identityLibs.nimbus.jose.jwt)

    // Hashing with SHA-2

    implementation(identityLibs.kotlincrypto.hash.sha2)
}

// Force-pin vulnerable transitive dependencies brought in by azure-identity → azure-core-http-netty.
// netty ≥4.1.133.Final fixes: CVE-2026-42583, CVE-2026-42587, CVE-2026-42579, CVE-2026-41417,
//   CVE-2026-42585, CVE-2026-42584 (netty-codec, netty-codec-dns, netty-codec-http, netty-codec-http2)
// jackson-core ≥2.18.6 fixes: SNYK-JAVA-COMFASTERXMLJACKSONCORE-15365924
configurations.all {
    resolutionStrategy.force(
        identityLibs.netty.codec,
        identityLibs.netty.codec.dns,
        identityLibs.netty.codec.http,
        identityLibs.netty.codec.http2,
        identityLibs.jackson.core,
        identityLibs.jackson.databind,
    )
}

tasks.test {
    useJUnitPlatform()
    // This manual smoke test uses a placeholder vault. Live Azure tests run in Enterprise CI.
    filter { excludeTestsMatching("AzureSDKKeyTest") }
}
mavenPublishing {
    pom {
        name.set("walt.id Crypto Azure")
        description.set("walt.id Crypto Azure Key Vault Integration")
    }
}
