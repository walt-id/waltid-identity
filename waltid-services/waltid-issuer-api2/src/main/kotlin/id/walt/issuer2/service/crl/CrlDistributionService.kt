package id.walt.issuer2.service.crl

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.revocation.CertificateRevocationListVerifier
import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.issuer2.config.CrlDistributionConfig
import id.walt.issuer2.config.CrlDistributionPoint
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

@Serializable
private data class CrlRecord(val number: String, val thisUpdate: Instant, val der: String) {
    fun requireSuccessorOf(previous: CrlRecord?) {
        if (previous == null || this == previous) return
        require(number.toBigInteger() > previous.number.toBigInteger() && thisUpdate >= previous.thisUpdate) {
            "CRL number $number or thisUpdate conflicts with the previously accepted CRL ${previous.number}"
        }
    }
}

internal class ServedCrl(val der: ByteArray, val etag: String)

internal class CrlDistributionService(
    config: CrlDistributionConfig,
    persistence: PersistenceConfiguration = ConfiguredPersistence.configuredBackend,
    private val clock: Clock = Clock.System,
) : AutoCloseable {
    private val logger = KotlinLogging.logger {}
    private val verifier = CertificateRevocationListVerifier()
    private val distributed = persistence.type != "memory"
    private val storage = lazy {
        ConfiguredPersistence(
            "issuer2_crl", Duration.INFINITE,
            encoding = { record: CrlRecord -> Json.encodeToString(record) },
            decoding = { Json.decodeFromString<CrlRecord>(it) },
            config = persistence,
        )
    }
    private val points = config.points.associate { it.name to Point(it) }
    private val refreshLock = Mutex()

    init {
        require(distributed || config.points.all { it.sourceFile != null }) { "Memory CRL distribution requires a sourceFile for each point" }
    }

    private class Point(val config: CrlDistributionPoint) {
        val issuer by lazy { X509CertificateUtil.parseCertificatePem(Files.readString(Path.of(config.trustedCaCertificateFile))) }
        @Volatile var current: Copy? = null
    }

    private class Copy(val record: CrlRecord, val nextUpdate: Instant, val served: ServedCrl)

    fun current(name: String): ServedCrl? {
        val point = points[name] ?: return null
        val copy = point.current ?: return null
        val now = clock.now()
        val caValidity = point.issuer.data.validity
        return copy.served.takeIf {
            now >= copy.record.thisUpdate && now < copy.nextUpdate && now in caValidity.notBefore..caValidity.notAfter
        }
    }

    /** Readers only see complete copies while a refresh is in progress. */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        refreshLock.withLock { refreshPoints() }
    }

    private suspend fun refreshPoints() {
        for ((name, point) in points) {
            point.config.sourceFile?.let { file ->
                attempt(name) {
                    val bytes = Files.newInputStream(Path.of(file)).use { it.readNBytes(CertificateRevocationListVerifier.MAX_DER_BYTES + 1) }
                    val copy = verifiedCopy(bytes, point)
                    copy.record.requireSuccessorOf(point.current?.record)
                    if (distributed) publish(name, copy.record) else point.current = copy
                }
            }
            // A publisher can recover the last published record even when its mounted file is unavailable.
            if (distributed) attempt(name) {
                val record = storage.value[name] ?: return@attempt
                val copy = verifiedCopy(Base64.getDecoder().decode(record.der), point)
                require(copy.record == record) { "Stored version differs from the signed CRL" }
                record.requireSuccessorOf(point.current?.record)
                point.current = copy
            }
        }
    }

    private suspend fun verifiedCopy(bytes: ByteArray, point: Point): Copy {
        val verified = verifier.verifyForIssuer(ByteString(bytes), point.issuer, clock.now())
        val record = CrlRecord(
            BigInteger(1, verified.number.toByteArray()).toString(), verified.thisUpdate, Base64.getEncoder().encodeToString(bytes),
        )
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        return Copy(record, verified.nextUpdate, ServedCrl(bytes, "\"$digest\""))
    }

    private fun publish(name: String, record: CrlRecord) {
        val store = storage.value
        do {
            val previous = store[name]
            record.requireSuccessorOf(previous)
            if (previous == record) return
        } while (!store.compareAndSet(name, previous, record))
    }

    private inline fun attempt(name: String, action: () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "CRL refresh failed for $name: ${e.message}" }
        }
    }

    override fun close() {
        if (storage.isInitialized()) storage.value.close()
    }
}
