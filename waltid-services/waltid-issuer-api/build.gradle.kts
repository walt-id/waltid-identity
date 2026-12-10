import io.ktor.plugin.features.*

plugins {
    id("waltid.ktorbackend")
    id("waltid.x509")
    id("waltid.ktordocker")
}

group = "id.walt"

x509 {
    iaca("onboarding-iaca") {
        subject = "C=US,CN=Example IACA"
        issuerAlternativeNameUri = "https://iaca.example.com"
    }
    iaca("onboarding-greek-iaca") {
        subject = "C=GR,CN=Η καλυτερότερη αρχή πιστοποίησης στον κόσμο,ST=Αττική,O=Υπουργείο Μεταφορών"
        issuerAlternativeNameUri = "https://iaca.gov.gr"
        issuerAlternativeNameEmail = "iaca@gov.gr"
        crlDistributionPointUri = "https://crl.gov.gr/iaca.crl"
    }
    documentSigner("onboarding-signer") {
        issuer = "onboarding-iaca"
        subject = "C=US,CN=Example DS"
        crlDistributionPointUri = "https://iaca.example.com/crl"
    }
    ca("sd-jwt-ca") {
        subject = "C=AT,CN=Example SD-JWT CA"
        pathLength = 0
    }
    leaf("sd-jwt-signer") {
        issuer = "sd-jwt-ca"
        subject = "C=AT,CN=Example SD-JWT Issuer"
    }
    iaca("issuance-iaca") {
        subject = "C=AT,CN=Example Issuance IACA"
        issuerAlternativeNameUri = "https://iaca.example.com"
    }
    documentSigner("issuance-signer") {
        issuer = "issuance-iaca"
        subject = "C=AT,CN=Example Issuance Document Signer"
        crlDistributionPointUri = "https://iaca.example.com/crl"
    }
}

tasks.processResources {
    dependsOn(tasks.generateX509Certificates)
    from(x509.outputDirectory) {
        include("*/certificate.pem", "onboarding-*/private.jwk.json", "issuance-signer/private.jwk.json", "sd-jwt-signer/private.jwk.json")
        into("issuer-examples")
    }
}

// The verifier documents the same mDL chain and only needs its public trust anchor.
val exampleIaca = configurations.consumable("exampleIaca")
artifacts.add(exampleIaca.name, x509.outputDirectory.file("issuance-iaca/certificate.pem")) {
    builtBy(tasks.generateX509Certificates)
}

dependencies {
    implementation(project(":waltid-libraries:waltid-library-commons"))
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
    testImplementation(project(":waltid-services:waltid-service-events"))
    testImplementation(kotlin("test"))
    testImplementation(identityLibs.kotlinx.coroutines.test)

    // OIDC
    api(project(":waltid-libraries:protocols:waltid-openid4vc"))

    // walt.id
    api(project(":waltid-libraries:crypto:waltid-crypto"))
    implementation(project(":waltid-libraries:crypto:waltid-x509"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto-aws"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto-azure"))

    api(project(":waltid-libraries:waltid-did"))

    api(project(":waltid-libraries:credentials:waltid-w3c-credentials"))
    api(project(":waltid-libraries:credentials:waltid-digital-credentials"))
    api(project(":waltid-libraries:credentials:waltid-verification-policies"))
    api(project(":waltid-libraries:credentials:waltid-mdoc-credentials"))
    api(project(":waltid-libraries:sdjwt:waltid-sdjwt"))

    // crypto
    implementation(identityLibs.java.cose)
    implementation(identityLibs.nimbus.jose.jwt)
    // Bouncy Castle
    implementation(identityLibs.bouncycastle.prov)
    implementation(identityLibs.bouncycastle.pkix)

    // Multiplatform / Hashes
    testImplementation(identityLibs.kotlincrypto.hash.sha2)
}

application {
    mainClass.set("id.walt.issuer.MainKt")
}

buildConfig {
    packageName("id.walt.issuer")
}

ktor {
    docker {
        portMappings.set(
            listOf(
                DockerPortMapping(7002, 7002, DockerPortMappingProtocol.TCP)
            )
        )
    }
}
