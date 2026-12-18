plugins {
    id("waltid.jvm.library")
    id("waltid.publish.maven")
}

group = "id.walt"

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}


dependencies {
    implementation(project(":waltid-libraries:waltid-library-commons"))
    implementation(identityLibs.nimbus.jose.jwt)

    configurations.all {
        exclude(group = "io.ktor", module = "ktor-client-cio")
    }

    api(project(":waltid-services:waltid-service-commons"))
    api(project(":waltid-libraries:protocols:waltid-openid4vci"))
    implementation(project(":waltid-libraries:crypto:waltid-crypto"))
    api(identityLibs.ktor.server.test.host)

    // Testing
    implementation(kotlin("test"))
    testImplementation(kotlin("test"))
    implementation(identityLibs.kotlinx.coroutines.service.test)
    implementation(identityLibs.ktor.client.java)
    implementation(identityLibs.ktor.client.content.negotiation)
    implementation(identityLibs.ktor.serialization.kotlinx.json)
    implementation(identityLibs.ktor.client.logging)
}

// Create a configuration for test artefacts
configurations {
    create("testArtifacts") {
        extendsFrom(configurations["testImplementation"])
        isCanBeConsumed = true
        isCanBeResolved = false
    }
}

// Package the test classes in a jar
val testJar = tasks.register<Jar>(Jar::class.toString()) {
    archiveClassifier.set("test")
    from(sourceSets["test"].output)
}

artifacts {
    add("testArtifacts", testJar)
}

mavenPublishing {
    pom {
        name.set("walt.id service-commons-test")
        description.set(
            """
            Kotlin/Java library for walt.id services-commons-test
            """.trimIndent()
        )
    }
}
