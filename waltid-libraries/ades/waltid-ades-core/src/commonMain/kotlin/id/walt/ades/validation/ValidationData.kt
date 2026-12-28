package id.walt.ades.validation

import id.walt.ades.asn1.Oids
import id.walt.ades.cms.CmsSignedData
import id.walt.ades.crypto.AdesDigestAlgorithm
import id.walt.ades.transport.AdesTransport
import id.walt.ades.x509.OcspCertId
import id.walt.ades.x509.OcspCertStatus
import id.walt.ades.x509.OcspResponse
import id.walt.ades.x509.Pem
import id.walt.ades.x509.RevocationReason
import id.walt.ades.x509.X509Certificate
import id.walt.ades.x509.X509Crl
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

private val log = KotlinLogging.logger {}

/** Certificates and revocation data, deduplicated, in insertion order. */
class ValidationData(
    certificates: Collection<X509Certificate> = emptyList(),
    crls: Collection<X509Crl> = emptyList(),
    ocsps: Collection<OcspResponse> = emptyList(),
) {
    private val certSet = LinkedHashSet(certificates)
    private val crlSet = LinkedHashSet(crls)
    private val ocspSet = LinkedHashSet(ocsps)

    val certificates: List<X509Certificate> get() = certSet.toList()
    val crls: List<X509Crl> get() = crlSet.toList()
    val ocsps: List<OcspResponse> get() = ocspSet.toList()

    fun add(certificate: X509Certificate) = certSet.add(certificate)
    fun add(crl: X509Crl) = crlSet.add(crl)
    fun add(ocsp: OcspResponse) = ocspSet.add(ocsp)
    fun addAll(other: ValidationData) {
        certSet += other.certSet; crlSet += other.crlSet; ocspSet += other.ocspSet
    }

    /** Certificate/status records carried by a CMS object, including an RFC 3161 token. */
    fun addAll(cms: CmsSignedData) {
        cms.certificates.forEach(::add)
        cms.crls.forEach(::add)
        cms.ocspResponses.forEach { bytes -> runCatching { OcspResponse(bytes) }.getOrNull()?.let(::add) }
    }

    fun contains(certificate: X509Certificate) = certificate in certSet
    fun contains(crl: X509Crl) = crl in crlSet
    fun contains(ocsp: OcspResponse) = ocsp in ocspSet

    /** Items present here but not in [existing] (to avoid duplicating validation data, e.g. Table 14 e/f). */
    fun minus(existing: ValidationData) = ValidationData(
        certSet.filterNot { existing.contains(it) }, crlSet.filterNot { existing.contains(it) }, ocspSet.filterNot { existing.contains(it) },
    )

    val isEmpty: Boolean get() = certSet.isEmpty() && crlSet.isEmpty() && ocspSet.isEmpty()

    fun copy() = ValidationData(certSet, crlSet, ocspSet)
}

sealed interface RevocationStatus {
    val source: Any?
    val issuedAt: Instant?

    data class Good(override val source: Any, override val issuedAt: Instant, val nextUpdate: Instant?) : RevocationStatus
    data class Revoked(override val source: Any, override val issuedAt: Instant, val revocationTime: Instant, val reason: RevocationReason) : RevocationStatus
    data class Unknown(val reason: String) : RevocationStatus {
        override val source: Any? = null
        override val issuedAt: Instant? = null
    }
}

/** Evidence selected for one certificate and the material needed to verify it offline. */
internal class ResolvedRevocation(
    val status: RevocationStatus,
    val responder: X509Certificate? = null,
    val responderCrl: X509Crl? = null,
)

internal fun RevocationStatus.isUsableAt(time: Instant, maximumAge: Duration?, evidenceAvailableAt: Instant = time): Boolean =
    when (this) {
        is RevocationStatus.Good -> isFreshAt(time, maximumAge, evidenceAvailableAt)
        is RevocationStatus.Revoked -> revocationTime <= time || issuedAt <= evidenceAvailableAt
        is RevocationStatus.Unknown -> false
    }

/** An explicit freshness constraint takes precedence over the issuer schedule (EN 319 102-1 §5.2.5). */
internal fun RevocationStatus.Good.isFreshAt(time: Instant, maximumAge: Duration?, evidenceAvailableAt: Instant = time): Boolean =
    issuedAt <= evidenceAvailableAt && (nextUpdate?.let { it >= time } ?: true) &&
        ((maximumAge == null && source is X509Crl && nextUpdate != null) || issuedAt >= time - (maximumAge ?: 1.days))

/**
 * Resolves issuers and revocation status from a [ValidationData] pool, optionally completing it online
 * (AIA caIssuers, OCSP responders, CRL distribution points). Fetched items are added to the pool, so the pool
 * doubles as the validation material to embed when augmenting to B-LT.
 */
class ValidationDataResolver(
    val pool: ValidationData,
    private val transport: AdesTransport?,
    private val trustAnchors: Collection<X509Certificate> = emptyList(),
    private val fetchOnline: Boolean = transport != null,
    /** Embedded CRLs must establish their scope using only the bytes available to an offline validator. */
    private val requireOfflineCrlCoverage: Boolean = false,
) {
    private val failedUrls = HashSet<String>()
    private val crlSources = mutableMapOf<X509Crl, String>()

    fun isTrustAnchor(cert: X509Certificate): Boolean =
        trustAnchors.any { it == cert || (it.subject.matches(cert.subject) && it.publicKey.encoded.contentEquals(cert.publicKey.encoded)) }

    suspend fun issuersOf(cert: X509Certificate): List<X509Certificate> {
        val local = (pool.certificates + trustAnchors).distinct().filter { it != cert || cert.isSelfIssued }.filter { cert.isIssuedBy(it) }
        if (local.isNotEmpty() || !fetchOnline) return local
        for (url in cert.caIssuersUrls.filter { it.startsWith("http") }) {
            val fetched = fetch(url) { transport!!.get(url) } ?: continue
            val certs = runCatching { parseCertificates(fetched) }.getOrElse { emptyList() }
            certs.forEach { pool.add(it) }
            certs.filter { cert.isIssuedBy(it) }.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return emptyList()
    }

    /** All chains from [cert] to an explicitly configured trust anchor. */
    suspend fun buildChains(cert: X509Certificate, maxDepth: Int = 10): List<List<X509Certificate>> {
        val result = mutableListOf<List<X509Certificate>>()
        suspend fun walk(chain: List<X509Certificate>) {
            val last = chain.last()
            if (isTrustAnchor(last)) {
                result += chain; return
            }
            if (chain.size >= maxDepth) return
            for (issuer in issuersOf(last)) if (issuer !in chain) walk(chain + issuer)
        }
        walk(listOf(cert))
        return result
    }

    /** Partial chain up to the last resolvable issuer, used for collecting validation data when no anchor is configured. */
    suspend fun bestEffortChain(cert: X509Certificate): List<X509Certificate> {
        val chain = mutableListOf(cert)
        while (chain.size < 10) {
            val last = chain.last()
            if (isTrustAnchor(last)) break
            val issuer = issuersOf(last).firstOrNull { it !in chain } ?: break
            chain += issuer
        }
        return chain
    }

    /**
     * Revocation status of [cert] (issued by [issuer]) as known at [time], using the latest-issued applicable
     * data in the pool; fetches online when nothing in the pool is [fresh] for [time].
     */
    suspend fun revocationStatus(
        cert: X509Certificate,
        issuer: X509Certificate,
        time: Instant,
        responderFreshness: Duration? = null,
        fresh: (RevocationStatus) -> Boolean = { true },
    ): RevocationStatus {
        val local = localEvidence(cert, issuer, responderFreshness)
        return selectEvidence(cert, issuer, time, responderFreshness, local, null, fresh)?.status
            ?: local.firstOrNull()?.status
            ?: RevocationStatus.Unknown("no revocation data for ${cert.subject}")
    }

    internal suspend fun collectEvidence(
        cert: X509Certificate,
        issuer: X509Certificate,
        time: Instant,
        reuseAfter: Instant,
    ): ResolvedRevocation? =
        selectEvidence(cert, issuer, time, null, localEvidence(cert, issuer, null), reuseAfter) {
            it.isUsableAt(time, maximumAge = null)
        }

    private suspend fun selectEvidence(
        cert: X509Certificate,
        issuer: X509Certificate,
        time: Instant,
        responderFreshness: Duration?,
        local: List<ResolvedRevocation>,
        reuseAfter: Instant?,
        fresh: (RevocationStatus) -> Boolean,
    ): ResolvedRevocation? {
        local.firstOrNull { it.status.revokedAtOrBefore(time) }?.let { return it }
        val usableLocal = local.firstOrNull { fresh(it.status) }
        if (usableLocal != null && (reuseAfter == null || usableLocal.status.issuedAt?.let { it >= reuseAfter } == true)) return usableLocal
        if (fetchOnline) {
            val acceptable: (RevocationStatus) -> Boolean = { it.revokedAtOrBefore(time) || fresh(it) }
            fetchOcspEvidence(cert, issuer, acceptable, responderFreshness)?.let { return it }
            fetchCrl(cert, issuer, acceptable)?.let { return ResolvedRevocation(it) }
        }
        return usableLocal
    }

    /** All applicable statuses from the pool, latest issued first. */
    suspend fun localStatuses(cert: X509Certificate, issuer: X509Certificate, responderFreshness: Duration? = null): List<RevocationStatus> =
        localEvidence(cert, issuer, responderFreshness).map { it.status }

    private suspend fun localEvidence(cert: X509Certificate, issuer: X509Certificate, responderFreshness: Duration?): List<ResolvedRevocation> {
        val evidence = mutableListOf<ResolvedRevocation>()
        for (ocsp in pool.ocsps) ocspEvidence(ocsp, cert, issuer, responderFreshness)?.let(evidence::add)
        for (crl in pool.crls) crlStatus(crl, cert, issuer)?.let { evidence.add(ResolvedRevocation(it)) }
        return evidence.sortedByDescending { it.status.issuedAt }
    }

    private fun RevocationStatus.revokedAtOrBefore(time: Instant) = this is RevocationStatus.Revoked && revocationTime <= time

    suspend fun ocspStatus(ocsp: OcspResponse, cert: X509Certificate, issuer: X509Certificate, responderFreshness: Duration? = null): RevocationStatus? =
        ocspEvidence(ocsp, cert, issuer, responderFreshness)?.status

    private suspend fun ocspEvidence(ocsp: OcspResponse, cert: X509Certificate, issuer: X509Certificate, responderFreshness: Duration?): ResolvedRevocation? {
        if (!ocsp.isSuccessful) return null
        val single = runCatching { ocsp.responseFor(cert, issuer) }.getOrNull() ?: return null
        val signer = ocsp.findSigner(pool.certificates + issuer) ?: return null.also { log.debug { "OCSP signer not found for ${cert.subject}" } }
        val authorized = signer == issuer || (signer.isIssuedBy(issuer) && Oids.EKU_OCSP_SIGNING in signer.extendedKeyUsage)
        if (!authorized || !ocsp.verifySignature(signer)) return null
        var responderCrl: X509Crl? = null
        if (signer != issuer) {
            val produced = ocsp.producedAt
            if (!signer.isValidAt(produced)) return null
            if (!signer.hasOcspNoCheck) {
                // Check a delegated responder using issuer CRLs, without recursively trusting another OCSP responder.
                fun usable(status: RevocationStatus) = status is RevocationStatus.Good &&
                    status.isFreshAt(produced, responderFreshness)
                val statuses = pool.crls.mapNotNull { crlStatus(it, signer, issuer) }.toMutableList()
                if (fetchOnline && statuses.none(::usable)) {
                    fetchCrl(signer, issuer) { it.revokedAtOrBefore(produced) || usable(it) }?.let(statuses::add)
                }
                if (statuses.any { it.revokedAtOrBefore(produced) }) return null
                responderCrl = statuses.firstOrNull(::usable)?.source as? X509Crl ?: return null
            }
        }
        signer.takeIf { it != issuer }?.let(pool::add)
        val status = when (val s = single.status) {
            OcspCertStatus.Good -> RevocationStatus.Good(ocsp, single.thisUpdate, single.nextUpdate)
            is OcspCertStatus.Revoked -> RevocationStatus.Revoked(ocsp, single.thisUpdate, s.revocationTime, s.reason)
            OcspCertStatus.Unknown -> return null
        }
        return ResolvedRevocation(status, signer.takeIf { it != issuer }, responderCrl)
    }

    suspend fun crlStatus(crl: X509Crl, cert: X509Certificate, issuer: X509Certificate): RevocationStatus? {
        if (!crl.issuer.matches(cert.issuer) || crl.isDelta || !runCatching { crl.covers(cert, crlSources[crl]) }.getOrDefault(false)) return null
        if (!crl.verifySignature(issuer)) return null
        val entry = crl.entryFor(cert)
        return if (entry != null && entry.reason != RevocationReason.REMOVE_FROM_CRL) {
            RevocationStatus.Revoked(crl, crl.thisUpdate, entry.revocationDate, entry.reason)
        } else {
            // RFC 5280 3.3 permits removing expired certificates; absence alone cannot prove historical good status.
            if (crl.thisUpdate > cert.notAfter &&
                !runCatching { crl.expiredCertificatesRetainedSince?.let { it <= cert.notAfter } == true }.getOrDefault(false)) return null
            RevocationStatus.Good(crl, crl.thisUpdate, crl.nextUpdate)
        }
    }

    suspend fun fetchOcsp(cert: X509Certificate, issuer: X509Certificate, fresh: (RevocationStatus) -> Boolean = { true },
        responderFreshness: Duration? = null): RevocationStatus? =
        fetchOcspEvidence(cert, issuer, fresh, responderFreshness)?.status

    private suspend fun fetchOcspEvidence(cert: X509Certificate, issuer: X509Certificate, fresh: (RevocationStatus) -> Boolean,
        responderFreshness: Duration?): ResolvedRevocation? {
        for (url in cert.ocspResponderUrls.filter { it.startsWith("http") }) {
            for (hash in listOf(AdesDigestAlgorithm.SHA1, AdesDigestAlgorithm.SHA256)) {
                val request = OcspResponse.request(OcspCertId.of(cert, issuer, hash))
                val bytes = fetch("$url#${hash.name}") { transport!!.post(url, "application/ocsp-request", request) } ?: continue
                val response = runCatching { OcspResponse(bytes) }.getOrNull() ?: continue
                val evidence = ocspEvidence(response, cert, issuer, responderFreshness) ?: continue
                pool.add(response)
                if (fresh(evidence.status)) return evidence
            }
        }
        return null
    }

    suspend fun fetchCrl(cert: X509Certificate, issuer: X509Certificate, fresh: (RevocationStatus) -> Boolean = { true }): RevocationStatus? {
        for (url in cert.crlDistributionPoints.filter { it.startsWith("http") }) {
            val bytes = fetch(url) { transport!!.get(url) } ?: continue
            val crl = runCatching { X509Crl(bytes) }.getOrNull() ?: continue
            if (!requireOfflineCrlCoverage) crlSources[crl] = url
            val status = crlStatus(crl, cert, issuer) ?: continue
            pool.add(crl)
            if (fresh(status)) return status
        }
        return null
    }

    private suspend fun fetch(key: String, block: suspend () -> ByteArray): ByteArray? {
        if (key in failedUrls) return null
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.debug { "Fetching $key failed: ${e.message}" }
            failedUrls += key
            null
        }
    }

    private fun parseCertificates(bytes: ByteArray): List<X509Certificate> = runCatching { Pem.certificates(bytes) }.getOrElse {
        // PKCS#7 certs-only bundle (application/pkcs7-mime)
        CmsSignedData(bytes).certificates
    }
}
