plugins {
    id("waltid.full.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.credentials"

kotlin {
    sourceSets {
        commonTest { kotlin.srcDir("src/commonTestFixtures/kotlin") }
        commonMain.dependencies {
            implementation(project(":waltid-libraries:waltid-library-commons"))
            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            // HTTP
            api(identityLibs.ktor.http) // UniformResourceIdentifier accepts Url.
            implementation(identityLibs.bundles.waltid.ktor.client)

            // Logging
            api(identityLibs.oshai.kotlinlogging) // IssuerSigned.log exposes KLogger.

            // Kotlinx
            implementation(identityLibs.kotlinx.datetime)

            // JSON
            implementation(identityLibs.kotlinx.serialization.json)

            implementation(identityLibs.jsonpathkt)

            // CBOR
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.kotlinx.serialization.cbor)

            // Crypto
            implementation(identityLibs.kotlincrypto.random) // SecureRandom

            implementation(identityLibs.kotlincrypto.hash.sha2) // SHA-224, SHA-256, SHA-384, SHA-512, SHA-512/t, SHA-512/224, SHA-512/256
            implementation(identityLibs.kotlincrypto.macs.hmac.sha2)

            /*
             * walt.id:
             */
            implementation(project(":waltid-libraries:waltid-library-commons"))
            implementation(project(":waltid-libraries:credentials:waltid-credential-mapping"))
            api(project(":waltid-libraries:crypto:waltid-cose"))
            api(project(":waltid-libraries:crypto:waltid-crypto"))
            api(project(":waltid-libraries:crypto:waltid-crypto2"))
            implementation(project(":waltid-libraries:crypto:waltid-jose"))
            api(project(":waltid-libraries:crypto:waltid-x509"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(identityLibs.slf4j.simple)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id Verification Policies")
        description.set("walt.id Verification Policies for Kotlin/Java")
    }
}
