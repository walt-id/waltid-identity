package id.walt.commons.testing

import id.walt.openid4vci.repository.authorization.AuthorizationGrantState
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLClassLoader
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Isolate process-wide service configuration, caches and connection pools between replicas. */
suspend fun <T> withIssuerReplica(
    mainClass: Class<*>,
    args: List<String>,
    properties: Map<String, String> = emptyMap(),
    environment: Map<String, String> = emptyMap(),
    block: suspend () -> T,
): T {
    val reports = Files.createDirectories(Path.of("build", "reports", "issuer-replicas").toAbsolutePath())
    val directory = Files.createTempDirectory(reports, "replica-")
    val ready = directory.resolve("ready")
    val log = directory.resolve("server.log")
    // Gradle test workers load the suite in a separate classloader from the worker main.
    val entries = generateSequence(mainClass.classLoader) { it.parent }.filterIsInstance<URLClassLoader>()
        .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).path }
        .toList().ifEmpty { System.getProperty("java.class.path").split(File.pathSeparator) }
    val classpath = directory.resolve("classpath.args")
    val escaped = entries.distinct().joinToString(File.pathSeparator).replace("\\", "\\\\").replace("\"", "\\\"")
    Files.writeString(classpath, "-cp \"$escaped\"")
    val command = listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m") +
        properties.map { (key, value) -> "-D$key=$value" } +
        listOf("@$classpath", mainClass.name, ready.toString()) + args
    val process = ProcessBuilder(command).apply { environment().putAll(environment) }
        .redirectErrorStream(true).redirectOutput(log.toFile()).start()
    var blockSucceeded = false
    try {
        withTimeout(2.minutes) {
            while (!Files.exists(ready)) {
                check(process.isAlive) { "Issuer replica exited with ${process.exitValue()}. See $log" }
                delay(100)
            }
        }
        val result = block()
        blockSucceeded = true
        return result
    } finally {
        process.outputStream.close()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        if (blockSucceeded && process.exitValue() == 0) {
            directory.toFile().deleteRecursively()
        } else {
            System.err.println("Issuer replica log retained at $log")
        }
    }
}

/** Both requests use the same code and client binding. Only the destination replica changes. */
suspend fun checkReplicaCodeExchange(
    authorizeOnA: suspend () -> String,
    exchangeOnA: suspend (String) -> HttpResponse,
    exchangeOnB: suspend (String) -> HttpResponse,
    grantState: suspend (String) -> AuthorizationGrantState?,
) {
    suspend fun assertToken(response: HttpResponse) {
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("access_token").jsonPrimitive.content.isNotBlank())
    }

    suspend fun assertInvalidGrant(response: HttpResponse) {
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val rejection = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("invalid_grant", rejection.getValue("error").jsonPrimitive.content)
        assertFalse("access_token" in rejection || "refresh_token" in rejection)
    }

    val sequential = authorizeOnA()
    assertToken(exchangeOnB(sequential))
    assertEquals(AuthorizationGrantState.ACTIVE, grantState(sequential))
    assertInvalidGrant(exchangeOnA(sequential))
    assertEquals(AuthorizationGrantState.REVOKED, grantState(sequential))

    val code = authorizeOnA()
    val replies = coroutineScope {
        val start = CompletableDeferred<Unit>()
        val jobs = listOf(exchangeOnA, exchangeOnB).map { exchange ->
            val ready = CompletableDeferred<Unit>()
            val response = async(Dispatchers.IO) {
                ready.complete(Unit)
                start.await()
                exchange(code)
            }
            ready to response
        }
        jobs.forEach { it.first.await() }
        start.complete(Unit)
        jobs.map { it.second }.awaitAll()
    }
    val (issued, rejected) = replies.partition { it.status == HttpStatusCode.OK }
    assertTrue(issued.size <= 1)
    issued.forEach { assertToken(it) }
    rejected.forEach { assertInvalidGrant(it) }
    assertEquals(AuthorizationGrantState.REVOKED, grantState(code))
}
