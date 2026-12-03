package id.walt.issuer2.repository

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.commons.persistence.RedisExpiringCounter
import id.walt.issuer2.testsupport.MetadataCertificateFixture
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.util.IPAddress
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import redis.clients.jedis.exceptions.JedisConnectionException
import java.math.BigInteger
import java.security.KeyStore
import java.time.Instant
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Tag("redis")
@Isolated // This test temporarily installs its own trusted CA in the default JVM SSL context.
class RedisTlsPersistenceTest {
    @Test
    fun authenticatedStandaloneAndClusterUseVerifiedTls() = withTlsRedis(matchingName = true) { redis ->
        val port = redis.firstMappedPort
        fun cli(vararg args: String) = redis.execInContainer(
            "redis-cli", "--tls", "--cacert", "/tmp/redis.crt", "-a", PASSWORD, "--no-auth-warning", *args,
        ).stdout.trim()
        assertEquals("OK", cli("CONFIG", "SET", "cluster-announce-tls-port", port.toString()))
        assertEquals("OK", cli("CLUSTER", "ADDSLOTSRANGE", "0", "16383"))
        runBlocking {
            withTimeout(30.seconds) {
                while ("cluster_state:ok" !in cli("CLUSTER", "INFO")) delay(100)
            }
        }
        for (type in listOf("redis", "redis-cluster")) {
            val config = PersistenceConfiguration(type, listOf(PersistenceNode(redis.host, port)), password = PASSWORD)
            store(config).use {
                it["test"] = type
                assertEquals(type, it["test"])
            }
            val counter = requireNotNull(RedisExpiringCounter.fromRedisNodes(type, config.nodes.orEmpty(), null, PASSWORD))
            assertEquals(1L, counter.incrementAndExpire("rate-limit-$type", 60))
        }
    }

    @Test
    fun connectionRejectsATrustedCertificateForAnotherHost() = withTlsRedis(matchingName = false) { redis ->
        val config = PersistenceConfiguration("redis", listOf(PersistenceNode(redis.host, redis.firstMappedPort)), password = PASSWORD)
        store(config).use {
            val error = assertFailsWith<JedisConnectionException> { it["test"] }
            assertTrue(generateSequence<Throwable>(error) { e -> e.cause }.any { e -> e is SSLHandshakeException })
        }
    }

    private fun store(config: PersistenceConfiguration) =
        ConfiguredPersistence<String>("redis_tls", Duration.INFINITE, { it }, { it }, config)

    private fun withTlsRedis(matchingName: Boolean, block: (GenericContainer<*>) -> Unit) {
        GenericContainer("redis:7-alpine").withExposedPorts(6379).use { redis ->
            val host = if (matchingName) redis.host else "other.example.invalid"
            val name = X500Name("CN=Redis test")
            val key = MetadataCertificateFixture.generateKey()
            val now = Instant.now()
            val certificate = JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date.from(now.minusSeconds(60)),
                Date.from(now.plusSeconds(3600)), name, key.public)
                .addExtension(Extension.subjectAlternativeName, false,
                    GeneralNames(GeneralName(if (IPAddress.isValid(host)) GeneralName.iPAddress else GeneralName.dNSName, host)))
                .build(JcaContentSignerBuilder("SHA256withECDSA").build(key.private))
            val trust = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setCertificateEntry("redis", JcaX509CertificateConverter().getCertificate(certificate))
            }
            val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
            val context = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
            redis.withCopyToContainer(Transferable.of(MetadataCertificateFixture.pem("CERTIFICATE", certificate.encoded)), "/tmp/redis.crt")
                .withCopyToContainer(Transferable.of(MetadataCertificateFixture.pem("PRIVATE KEY", key.private.encoded)), "/tmp/redis.key")
                .withCommand("redis-server", "--port", "0", "--tls-port", "6379", "--tls-cert-file", "/tmp/redis.crt",
                    "--tls-key-file", "/tmp/redis.key", "--tls-ca-cert-file", "/tmp/redis.crt", "--tls-auth-clients", "no",
                    "--cluster-enabled", "yes", "--tls-cluster", "yes", "--cluster-announce-hostname", redis.host,
                    "--cluster-preferred-endpoint-type", "hostname", "--requirepass", PASSWORD)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*\\n", 1))
            redis.start()
            val original = SSLContext.getDefault()
            SSLContext.setDefault(context)
            try {
                block(redis)
            } finally {
                SSLContext.setDefault(original)
            }
        }
    }

    private companion object {
        const val PASSWORD = "redis-test-only"
    }
}
