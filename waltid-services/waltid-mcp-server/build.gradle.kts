plugins {
    id("waltid.backend")
    id("waltid.licensee")
    application
}

group = "id.walt"

// Talks to the walt.id services over HTTP only. Do not add project(...) dependencies: the MCP SDK needs a newer
// kotlinx-serialization than the patched build used by the walt.id libraries.
dependencies {
    implementation(identityLibs.mcp.sdk.server)
    implementation(identityLibs.ktor.client.core)
    implementation(identityLibs.ktor.client.java)
    implementation(identityLibs.kotlinx.coroutines.core)
    implementation(identityLibs.kotlinx.io.core)

    // Writes to stderr by default; stdout carries the MCP protocol
    implementation(identityLibs.slf4j.simple)

    testImplementation(kotlin("test"))
    testImplementation(identityLibs.ktor.client.mock)
    testImplementation(identityLibs.mcp.sdk.client)
    testImplementation(identityLibs.mcp.sdk.testing)
}

application {
    mainClass.set("id.walt.mcp.MainKt")
}

tasks.jar {
    manifest {
        attributes("Implementation-Version" to project.version)
    }
}

tasks.test {
    useJUnitPlatform()
}
