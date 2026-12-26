plugins {
    id("waltid.jvm.library")
    id("waltid.publish.maven")
    alias(identityLibs.plugins.buildconfig)
}

group = "id.walt"

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}


dependencies {
    implementation(identityLibs.nimbus.jose.jwt)
    api(project(":waltid-libraries:waltid-library-commons"))

    api(project(":waltid-libraries:web:waltid-web-data-fetching"))

    api(project(":waltid-libraries:waltid-did"))

    // Ktor
    api(identityLibs.ktor.server.core)
    api(identityLibs.ktor.server.cors)
    api(identityLibs.ktor.server.cio)
    api(identityLibs.ktor.server.status.pages)
    implementation(identityLibs.ktor.server.sse)
    api(identityLibs.ktor.server.content.negotiation)
    api(identityLibs.ktor.serialization.kotlinx.json)
    implementation(identityLibs.ktor.server.auth)
    implementation(identityLibs.ktor.client.java)
    implementation(identityLibs.ktor.client.okhttp) // okhttp3 for fetchBinaryFile

    // Logging
    api(identityLibs.klogging) // JVM + ~JS
    implementation(identityLibs.slf4j.klogging)
    implementation(identityLibs.slf4j.julbridge)

    // CLI
    api(identityLibs.clikt.core)

    // Config
    api(identityLibs.hoplite.core)
    api(identityLibs.hoplite.hocon)
    implementation(identityLibs.typesafe.config)
    api(identityLibs.hoplite.hikaricp)

    // Kotlinx.serialization
    api(identityLibs.kotlinx.serialization.json)

    // Health checks
    api(identityLibs.sksamuel.cohort)

    // OpenAPI
    api(platform(identityLibs.jackson.bom.tools))
    api(identityLibs.smiley4.service.openapi)
    implementation(identityLibs.smiley4.service.swagger.ui)
    implementation(identityLibs.swagger.ui)
    implementation(identityLibs.smiley4.service.redoc)
    implementation(libs.bundles.smiley4.schema.kenerator)
    constraints {
        api(identityLibs.guava) {
            because("Swagger Parser's transitive Guava dependency is affected by GHSA-xxph-c9ww-hj94")
        }
    }

    // Persistence
    api(identityLibs.cache4k)
    api(identityLibs.jedis)
    constraints {
        api(identityLibs.json.java) {
            because("Jedis's transitive JSON-java dependency is affected by CVE-2026-59171")
        }
    }

    // Testing
    testImplementation(identityLibs.bundles.waltid.ktortesting)
}

mavenPublishing {
    pom {
        name.set("walt.id service-commons")
        description.set(
            """
            Kotlin/Java library for the walt.id services-commons
            """.trimIndent()
        )
    }
}
