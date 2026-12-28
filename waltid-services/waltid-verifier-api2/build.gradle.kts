import io.ktor.plugin.features.*

plugins {
    id("waltid.ktorbackend")   // Handles Kotlin, App config, Start scripts, Version props
    id("waltid.ktordocker")    // Handles Jib, Docker credentials, Platforms
    id("waltid.x509")          // Test mdoc issuer certificates
}

group = "id.walt"

tasks.test {
    // Let Klogging load the test resource and its direct-post capture sink.
    setEnvironment(environment - setOf("KLOGGING_CONFIG_PATH", "KLOGGING_CONFIG_JSON_PATH"))
}

dependencies {
    testImplementation(project(":waltid-libraries:credentials:waltid-status-list"))
    api(project(":waltid-services:waltid-service-commons"))

    /* -- KTOR -- */

    // Ktor server
    implementation(identityLibs.ktor.server.core)
    implementation(identityLibs.ktor.server.auth)
    implementation(identityLibs.ktor.server.sessions)
    implementation(identityLibs.ktor.server.authjwt)
    implementation(identityLibs.ktor.server.auto.head.response)
    implementation(identityLibs.ktor.server.double.receive)
    implementation(identityLibs.ktor.server.host.common)
    implementation(identityLibs.ktor.server.status.pages)
    implementation(identityLibs.ktor.server.compression)
    implementation(identityLibs.ktor.server.cors)
    implementation(identityLibs.ktor.server.forwarded.header)
    implementation(identityLibs.ktor.server.call.logging)
    implementation(identityLibs.ktor.server.call.id)
    implementation(identityLibs.ktor.server.content.negotiation)
    implementation(identityLibs.ktor.server.cio)
    implementation(identityLibs.ktor.server.sse)

    // Ktor client
    implementation(identityLibs.ktor.client.core)
    implementation(identityLibs.ktor.client.serialization)
    implementation(identityLibs.ktor.client.content.negotiation)
    implementation(identityLibs.ktor.client.json)
    implementation(identityLibs.ktor.client.java)
    implementation(identityLibs.ktor.client.logging)


    /* -- Kotlin -- */

    // Kotlinx.serialization
    implementation(identityLibs.ktor.serialization.kotlinx.json)

    // Date
    implementation(identityLibs.kotlinx.datetime)

    // Coroutines
    implementation(identityLibs.kotlinx.coroutines.core)

    /* -- Misc --*/

    // Config
    implementation(identityLibs.hoplite.core)
    implementation(identityLibs.hoplite.hocon)

    // Logging
    implementation(identityLibs.oshai.kotlinlogging)
    implementation(identityLibs.slf4j.julbridge)
    implementation(identityLibs.klogging)
    implementation(identityLibs.slf4j.klogging)

    // Test
    testImplementation(identityLibs.bundles.waltid.ktortesting)
    testImplementation(identityLibs.kotlinx.coroutines.test)
    testImplementation(project(":waltid-libraries:credentials:waltid-registration-certificates"))
    testImplementation(identityLibs.kotlinx.serialization.cbor)
    testImplementation(identityLibs.bouncycastle.prov)
    testImplementation(project(":waltid-services:waltid-service-commons-test"))
    testImplementation(project(":waltid-libraries:protocols:waltid-openid4vp-wallet"))
    testImplementation(project(":waltid-libraries:credentials:waltid-holder-policies"))
    testImplementation(project(":waltid-libraries:credentials:waltid-status-list"))
    testImplementation(project(":waltid-libraries:credentials:waltid-verification-policies2-vp"))

    api(project(":waltid-libraries:credentials:waltid-dcql"))
    api(project(":waltid-libraries:credentials:waltid-digital-credentials"))
    api(project(":waltid-libraries:credentials:waltid-verification-policies2"))
    api(project(":waltid-libraries:credentials:waltid-verification-policies2-vp"))
    api(project(":waltid-libraries:credentials:waltid-vical"))
    api(project(":waltid-libraries:protocols:waltid-openid4vp"))
    api(project(":waltid-libraries:protocols:waltid-openid4vp-verifier"))
    api(project(":waltid-libraries:protocols:waltid-openid4vp-verifier-openapi"))
    implementation(project(":waltid-libraries:protocols:waltid-18013-7-verifier"))
    implementation(project(":waltid-libraries:crypto:waltid-jose"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto2-migration-v1"))
    implementation(project(":waltid-libraries:web:waltid-ktor-notifications"))
}

application {
    mainClass.set("id.walt.verifier2.MainKt")
}

// ISO 18013-5 issuer chain the mdoc tests sign their fixtures with (see MdlTestFixture.kt).
x509 {
    outputDirectory = layout.buildDirectory.dir("generated/x509/test")
    iaca("mdl-fixture-iaca") {
        subject = "C=AT,CN=Waltid Test IACA"
        issuerAlternativeNameUri = "https://walt.id"
    }
    documentSigner("mdl-fixture-ds") {
        issuer = "mdl-fixture-iaca"
        subject = "C=AT,CN=Waltid Test Document Signer"
        crlDistributionPointUri = "https://walt.id/crl"
    }
}
sourceSets.test {
    kotlin.srcDir("../../waltid-libraries/protocols/waltid-openid4vp-verifier/src/jvmTestFixtures/kotlin")
    kotlin.srcDir("../../waltid-libraries/credentials/waltid-registration-certificates/src/commonTestFixtures/kotlin")
    kotlin.srcDir("../../waltid-libraries/credentials/waltid-credential-status/src/jvmTestFixtures/kotlin")
    resources.srcDir(files(x509.outputDirectory).builtBy(tasks.generateX509Certificates))
}

buildConfig {
    packageName("id.walt.verifier2")
}

ktor {
    docker {
        portMappings.set(listOf(DockerPortMapping(7003, 7003, DockerPortMappingProtocol.TCP)))
    }
}
