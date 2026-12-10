plugins {
    id("waltid.full.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.protocols"

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":waltid-libraries:credentials:waltid-registration-certificates"))
            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            // HTTP
            implementation(identityLibs.bundles.waltid.ktor.client)

            // Logging
            implementation(identityLibs.oshai.kotlinlogging)

            // Kotlinx
            implementation(identityLibs.kotlinx.datetime)

            // JSON
            implementation(identityLibs.kotlinx.serialization.json)

            // Crypto
            implementation(identityLibs.kotlincrypto.hash.sha2)

            // Temp
            // Bouncy Castle
            implementation(identityLibs.bouncycastle.prov)
            implementation(identityLibs.bouncycastle.pkix)
            // JOSE
            implementation(identityLibs.nimbus.jose.jwt)

            /*
             * walt.id:
             */
            implementation(project(":waltid-libraries:protocols:waltid-openid4vp"))
            implementation(project(":waltid-libraries:credentials:waltid-dcql"))
            implementation(project(":waltid-libraries:credentials:waltid-verification-policies2"))
            implementation(project(":waltid-libraries:credentials:waltid-digital-credentials"))
            implementation(project(":waltid-libraries:credentials:waltid-credential-key-resolver"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto2"))
            implementation(project(":waltid-libraries:crypto:waltid-jose"))
            api(project(":waltid-libraries:crypto:waltid-x509"))
            // ClientIdX509TrustRegistry exposes the trust-decision port
            api(project(":waltid-libraries:credentials:waltid-trust-decision"))
            implementation(project(":waltid-libraries:web:waltid-ktor-notifications-core"))
            implementation(project(":waltid-libraries:waltid-did"))
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            // Logging
            implementation(identityLibs.slf4j.simple)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id OpenID4VP Client ID Prefix parsing")
        description.set("walt.id Kotlin/Java library for parsing OpenID4VP Client ID Prefixes")
    }
}
