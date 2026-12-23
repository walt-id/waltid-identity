plugins {
    id("waltid.multiplatform.library")
    id("waltid.publish.maven")
    id("waltid.publish.npm")
}

group = "id.walt.policies"


kotlin {
    js {
        outputModuleName = "verification-policies"
    }

    if (enableIosBuild) {
        iosArm64()
        iosSimulatorArm64()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":waltid-libraries:waltid-library-commons"))
            implementation(identityLibs.jsonpathkt)
            // JSON
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.optimumcode.jsonschemavalidator)

            implementation(project(":waltid-libraries:credentials:waltid-w3c-credentials"))
            implementation(project(":waltid-libraries:credentials:waltid-dif-definitions-parser"))
            implementation(project(":waltid-libraries:sdjwt:waltid-sdjwt"))
            implementation(project(":waltid-libraries:credentials:waltid-mdoc-credentials"))
            implementation(project(":waltid-libraries:credentials:waltid-status-list"))
            implementation(project(":waltid-libraries:credentials:waltid-digital-credentials"))
            implementation(project(":waltid-libraries:credentials:waltid-verification-policies2"))
            implementation(project(":waltid-libraries:credentials:waltid-credential-key-resolver"))
            implementation(project(":waltid-libraries:crypto:waltid-crypto"))//for Base64Utils
            implementation(project(":waltid-libraries:crypto:waltid-cose"))
            implementation(project(":waltid-libraries:web:waltid-web-data-fetching"))

            // Kotlinx
            implementation(identityLibs.kotlinx.datetime)

            // Ktor client
            implementation(identityLibs.bundles.waltid.ktor.client)

            // Loggin
            implementation(identityLibs.oshai.kotlinlogging)

            // Coroutines
            implementation(identityLibs.kotlinx.coroutines.core)

            implementation(identityLibs.korlibs.io)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(identityLibs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(identityLibs.kotlinx.serialization.json)
            implementation(identityLibs.slf4j.simple)
            implementation(project(":waltid-libraries:waltid-did"))
            implementation(project(":waltid-libraries:crypto:waltid-x509"))
            implementation(identityLibs.junit.jupiter.params)
            implementation(identityLibs.ktor.server.test.host)
            implementation(identityLibs.ktor.server.content.negotiation)
            implementation(identityLibs.ktor.server.netty)
            implementation(identityLibs.mockk)
        }
    }
}

mavenPublishing {
    pom {
        name.set("walt.id verification policies")
        description.set(
            """
            Kotlin/Java library for Verification Policies
            """.trimIndent()
        )
    }
}
