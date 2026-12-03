package id.walt.issuer2.service.crl

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.revocation.CertificateRevocationListVerifier
import id.walt.certificate.x509.revocation.CrlFailure
import id.walt.certificate.x509.revocation.CrlValidationException
import id.walt.certificate.x509.revocation.VerifiedCrl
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
    constructor(version: VerifiedCrl, der: String) : this(
        BigInteger(1, version.number.toByteArray()).toString(), version.thisUpdate, der,
    )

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
        ConfiguredPersistence<String>("issuer2_crl", Duration.INFINITE, { it }, { it }, persistence)
    }
    private val points = config.points.associate { it.name to Point(it) }
    private val refreshLock = Mutex()

    init {
        require(distributed || config.points.all { it.sourceFile != null || it.sourceDerBase64 != null }) {
            "Memory CRL distribution requires sourceFile or sourceDerBase64 for each point"
        }
    }

    private class Point(val config: CrlDistributionPoint) {
        val issuer by lazy {
            val pem = config.trustedCaCertificatePem ?: Files.readString(Path.of(requireNotNull(config.trustedCaCertificateFile)))
            X509CertificateUtil.parseCertificatePem(pem)
        }

        fun sourceBytes(): ByteArray? {
            val maxBytes = CertificateRevocationListVerifier.MAX_DER_BYTES
            config.sourceDerBase64?.let { encoded ->
                require(encoded.length <= (maxBytes + 2) / 3 * 4) { "Inline CRL exceeds the size limit" }
                return Base64.getDecoder().decode(encoded)
            }
            return config.sourceFile?.let { file ->
                Files.newInputStream(Path.of(file)).use { it.readNBytes(maxBytes + 1) }
            }
        }

        val storageKey by lazy {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(issuer.data.subjectDnRaw.toByteArray())
            val authority = digest.digest(issuer.data.subjectPublicKeyInfo.encodedDer.toByteArray()).toHexString()
            "${config.name}:$authority"
        }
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
            attempt(name) {
                val bytes = point.sourceBytes() ?: return@attempt
                val copy = verifiedCopy(bytes, point)
                copy.record.requireSuccessorOf(point.current?.record)
                if (distributed) publish(point, copy.record) else point.current = copy
            }
            // A publisher can recover the last published record even when its mounted file is unavailable.
            if (distributed) attempt(name) {
                val stored = storage.value[point.storageKey] ?: storage.value[name] ?: return@attempt
                val record = Json.decodeFromString<CrlRecord>(stored)
                val copy = verifiedCopy(Base64.getDecoder().decode(record.der), point)
                require(copy.record == record) { "Stored version differs from the signed CRL" }
                record.requireSuccessorOf(point.current?.record)
                point.current = copy
            }
        }
    }

    private suspend fun verifiedCopy(bytes: ByteArray, point: Point): Copy {
        val verified = verifier.verifyMdocForIssuer(ByteString(bytes), point.issuer, clock.now())
        val record = CrlRecord(verified, Base64.getEncoder().encodeToString(bytes))
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        return Copy(record, verified.nextUpdate, ServedCrl(bytes, "\"$digest\""))
    }

    private suspend fun publish(point: Point, record: CrlRecord) {
        val store = storage.value
        val key = point.storageKey
        val replacement = Json.encodeToString(record)
        do {
            val previous = store[key]
            if (previous == replacement) return
            val signedPrevious = previous?.let { authenticatedRecord(it, point) } ?: previousRouteRecord(point)
            record.requireSuccessorOf(signedPrevious)
            // Compare the exact stored bytes, including any older publisher's JSON formatting.
        } while (!store.compareAndSet(key, previous, replacement))
    }

    private suspend fun authenticatedRecord(stored: String, point: Point): CrlRecord {
        val der = Json.decodeFromString<CrlRecord>(stored).der
        val bytes = ByteString(Base64.getDecoder().decode(der))
        return CrlRecord(verifier.authenticateVersionForIssuer(bytes, point.issuer), der)
    }

    /** A route-only record from an earlier publisher can supply this authority's starting version. */
    private suspend fun previousRouteRecord(point: Point): CrlRecord? {
        val previous = storage.value[point.config.name] ?: return null
        return try {
            authenticatedRecord(previous, point)
        } catch (e: CrlValidationException) {
            if (e.reason != CrlFailure.ISSUER_MISMATCH && e.reason != CrlFailure.INVALID_SIGNATURE) throw e
            null
        }
    }

    private inline fun attempt(name: String, action: () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = (e as? CrlValidationException)?.reason?.name ?: e.javaClass.simpleName
            logger.warn { "CRL refresh failed for $name ($reason)" }
        }
    }

    override fun close() {
        if (storage.isInitialized()) storage.value.close()
    }
}
