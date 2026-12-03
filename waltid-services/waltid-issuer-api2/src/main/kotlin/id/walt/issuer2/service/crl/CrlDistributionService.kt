package id.walt.issuer2.service.crl

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.revocation.CertificateRevocationListVerifier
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

// Earlier publishers included unsigned version fields in this envelope.
@Serializable
private data class CrlRecord(val der: String)

private val recordJson = Json { ignoreUnknownKeys = true }

private fun VerifiedCrl.requireNewerThan(previous: VerifiedCrl) {
    require(BigInteger(1, number.toByteArray()) > BigInteger(1, previous.number.toByteArray()) && thisUpdate >= previous.thisUpdate) {
        "CRL number or thisUpdate conflicts with the previously accepted CRL"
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
        val issuer by lazy { X509CertificateUtil.parseCertificatePem(config.trustedCaCertificatePem) }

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

    private class Copy(val version: VerifiedCrl, val served: ServedCrl) {
        fun requireSuccessorOf(previous: Copy?) {
            if (previous != null && served.etag != previous.served.etag) version.requireNewerThan(previous.version)
        }
    }

    fun current(name: String): ServedCrl? {
        val point = points[name] ?: return null
        val copy = point.current ?: return null
        val now = clock.now()
        val caValidity = point.issuer.data.validity
        return copy.served.takeIf {
            now >= copy.version.thisUpdate && now < copy.version.nextUpdate && now in caValidity.notBefore..caValidity.notAfter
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
                copy.requireSuccessorOf(point.current)
                if (distributed) publish(point, copy) else point.current = copy
            }
            // A publisher can recover the last published record even when its mounted file is unavailable.
            if (distributed) attempt(name) {
                val stored = storage.value[point.storageKey] ?: return@attempt
                val copy = verifiedCopy(decodeStoredDer(stored), point)
                copy.requireSuccessorOf(point.current)
                point.current = copy
            }
        }
    }

    private suspend fun verifiedCopy(bytes: ByteArray, point: Point): Copy {
        val verified = verifier.verifyMdocForIssuer(ByteString(bytes), point.issuer, clock.now())
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        return Copy(verified, ServedCrl(bytes, "\"$digest\""))
    }

    private suspend fun publish(point: Point, copy: Copy) {
        val store = storage.value
        val key = point.storageKey
        val replacement = recordJson.encodeToString(CrlRecord(Base64.getEncoder().encodeToString(copy.served.der)))
        do {
            val previous = store[key]
            if (previous == replacement) return
            if (previous != null) {
                val der = decodeStoredDer(previous)
                if (!der.contentEquals(copy.served.der)) {
                    // Expired CRLs still establish the last signed number after a restart.
                    copy.version.requireNewerThan(verifier.authenticateVersionForIssuer(ByteString(der), point.issuer))
                }
            }
            // Compare the exact stored bytes, including any older publisher's JSON formatting.
        } while (!store.compareAndSet(key, previous, replacement))
    }

    private fun decodeStoredDer(stored: String): ByteArray =
        Base64.getDecoder().decode(recordJson.decodeFromString<CrlRecord>(stored).der)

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
