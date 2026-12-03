package id.walt.issuer2.crl

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.issuer2.service.crl.CrlDistributionService
import id.walt.issuer2.web.installCrlDistribution
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Tag("redis")
class RedisCrlDistributionTest {
    @TempDir lateinit var directory: Path

    @Test
    fun standaloneRedisDistributesSignedFiles() = runBlocking {
        GenericContainer("redis:7-alpine").withExposedPorts(6379).use { redis ->
            redis.start()
            exerciseDistribution(redis, "redis", 6379)
        }
    }

    @Test
    fun redisClusterDistributesSignedFiles() = runBlocking {
        val ports = listOf(7000, 7001, 7002)
        // All three masters share a loopback cluster bus. Clients discover the individually mapped ports.
        val start = ports.joinToString("\n") { port ->
            "mkdir /tmp/node-$port && redis-server --port $port --dir /tmp/node-$port --cluster-enabled yes " +
                "--cluster-config-file nodes.conf --cluster-announce-ip 127.0.0.1 --daemonize yes"
        }
        GenericContainer("redis:7-alpine").withExposedPorts(*ports.toTypedArray())
            .withCommand("sh", "-ec", "$start\nexec tail -f /dev/null")
            .waitingFor(Wait.forSuccessfulCommand("redis-cli -p 7002 ping"))
            .use { redis ->
                redis.start()
                fun cli(port: Int, vararg args: String): String {
                    val result = redis.execInContainer("redis-cli", "-p", port.toString(), *args)
                    check(result.exitCode == 0 && !result.stdout.startsWith("ERR")) { result.stdout + result.stderr }
                    return result.stdout.trim()
                }
                for (port in ports) {
                    cli(port, "CONFIG", "SET", "cluster-announce-port", redis.getMappedPort(port).toString(),
                        "cluster-announce-hostname", redis.host, "cluster-preferred-endpoint-type", "hostname")
                }
                for (port in ports.drop(1)) cli(7000, "CLUSTER", "MEET", "127.0.0.1", port.toString(), (port + 10000).toString())
                cli(7000, "CLUSTER", "ADDSLOTSRANGE", "0", "5460")
                cli(7001, "CLUSTER", "ADDSLOTSRANGE", "5461", "10922")
                cli(7002, "CLUSTER", "ADDSLOTSRANGE", "10923", "16383")
                withTimeout(30.seconds) {
                    while (ports.any { "cluster_state:ok" !in cli(it, "CLUSTER", "INFO") }) delay(100)
                }
                exerciseDistribution(redis, "redis-cluster", ports.first())
            }
    }

    private suspend fun exerciseDistribution(redis: GenericContainer<*>, type: String, port: Int) {
        val persistence = PersistenceConfiguration(type, listOf(PersistenceNode(redis.host, redis.getMappedPort(port))))
        val ca = TestCrlAuthority(directory)
        val path = "/crl/test.crl"
        suspend fun instance(
            publisher: Boolean,
            authority: TestCrlAuthority = ca,
            check: suspend (TestApplication, CrlDistributionService) -> Unit,
        ) {
            val config = authority.config(withFile = publisher, interval = 3600)
            val service = CrlDistributionService(config, persistence, authority.clock)
            val app = TestApplication { application { installCrlDistribution(config, service) } }
            try {
                app.start()
                check(app, service)
            } finally {
                app.stop()
            }
        }

        val firstNumber = BigInteger.ONE.shiftLeft(90)
        val first = ca.crl(firstNumber)
        val next = ca.crl(firstNumber + BigInteger.ONE, revoked = true)
        instance(false) { replica, reader ->
            assertEquals(HttpStatusCode.ServiceUnavailable, replica.client.get(path).status)
            // An earlier publisher stored the last signed CRL under the route name alone.
            ConfiguredPersistence<String>("issuer2_crl", Duration.INFINITE, { it }, { it }, persistence).use { store ->
                store["test.crl"] = buildJsonObject {
                    put("number", firstNumber.toString())
                    put("thisUpdate", ca.start.toString())
                    put("der", Base64.getEncoder().encodeToString(first))
                }.toString()
            }
            reader.refresh()
            assertContentEquals(first, replica.client.get(path).body<ByteArray>())
            Files.write(ca.source, ca.crl(BigInteger.ONE))
            instance(true) { publisher, _ ->
                assertContentEquals(first, publisher.client.get(path).body<ByteArray>())
            }
            Files.write(ca.source, first)
            instance(true) { publisher, writer ->
                assertContentEquals(first, publisher.client.get(path).body<ByteArray>())
                reader.refresh()
                assertContentEquals(first, replica.client.get(path).body<ByteArray>())
                Files.write(ca.source, next)
                writer.refresh()
                writer.refresh() // An identical publication is idempotent.
                for (invalid in listOf(first, ca.crl(firstNumber + BigInteger.ONE), next.copyOf(20))) {
                    Files.write(ca.source, invalid)
                    writer.refresh()
                    assertContentEquals(next, publisher.client.get(path).body<ByteArray>())
                }
            }
            reader.refresh()
            assertContentEquals(next, replica.client.get(path).body<ByteArray>())
            // A restarted publisher must recover the version from the signed DER if the stored fields disagree.
            ConfiguredPersistence<String>("issuer2_crl", Duration.INFINITE, { it }, { it }, persistence).use { store ->
                val key = store.listAllKeys().single { it.startsWith("test.crl:") }
                val original = checkNotNull(store[key])
                val inconsistent = buildJsonObject {
                    put("der", Json.parseToJsonElement(original).jsonObject.getValue("der"))
                    put("number", "0")
                    put("thisUpdate", (ca.start - 1.seconds).toString())
                }.toString()
                store[key] = inconsistent
                Files.write(ca.source, first)
                instance(true) { restarted, _ ->
                    assertEquals(HttpStatusCode.ServiceUnavailable, restarted.client.get(path).status)
                    assertEquals(inconsistent, store[key])
                }
                Files.write(ca.source, next)
                instance(true) { restarted, _ ->
                    assertContentEquals(next, restarted.client.get(path).body<ByteArray>())
                    assertEquals(original, store[key])
                }
            }
            Files.delete(ca.source)
            val replacementCa = TestCrlAuthority(Files.createDirectory(directory.resolve("replacement")))
            val replacement = replacementCa.crl(BigInteger.ONE)
            instance(false, replacementCa) { newReplica, newReader ->
                assertEquals(HttpStatusCode.ServiceUnavailable, newReplica.client.get(path).status)
                Files.write(replacementCa.source, replacement)
                instance(true, replacementCa) { newPublisher, _ ->
                    val response = newPublisher.client.get(path)
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertContentEquals(replacement, response.body<ByteArray>())
                }
                newReader.refresh()
                assertContentEquals(replacement, newReplica.client.get(path).body<ByteArray>())
                reader.refresh()
                assertContentEquals(next, replica.client.get(path).body<ByteArray>())
            }
            ca.writeCertificate(BigInteger.TWO)
            instance(false) { restarted, recovered ->
                assertContentEquals(next, restarted.client.get(path).body<ByteArray>())
                redis.stop()
                recovered.refresh()
                assertContentEquals(next, restarted.client.get(path).body<ByteArray>())
                ca.now = ca.end
                assertEquals(HttpStatusCode.ServiceUnavailable, restarted.client.get(path).status)
            }
        }
    }
}
